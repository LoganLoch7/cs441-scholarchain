package scholarchain.hadoop.io

import java.io.{DataInput, DataOutput, IOException, InputStream}

import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, Writable, WritableUtils}
import org.apache.hadoop.io.compress.CompressionCodecFactory
import org.apache.hadoop.mapreduce.{InputSplit, JobContext, RecordReader, TaskAttemptContext}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, FileSplit}

import scholarchain.hadoop.pipeline.TaskConf

/** Map input value of [[DblpRecordInputFormat]]: one [[Chunk]] (record, truncated record, oversize
  * record or rejected gap) with its absolute byte offset.
  */
final class DblpChunk extends Writable:
  private var current: Chunk =
    Chunk(ChunkKind.Record, "", 0L, 0L, "", Array.emptyByteArray, complete = true)

  def chunk: Chunk = current
  def set(c: Chunk): Unit = current = c

  override def write(out: DataOutput): Unit =
    WritableUtils.writeVInt(out, current.kind.ordinal)
    WritableUtils.writeString(out, current.name)
    out.writeLong(current.offset)
    out.writeLong(current.length)
    WritableUtils.writeString(out, current.sha256)
    WritableUtils.writeVInt(out, current.bytes.length)
    out.write(current.bytes)
    out.writeBoolean(current.complete)

  override def readFields(in: DataInput): Unit =
    val kind = ChunkKind.fromOrdinal(WritableUtils.readVInt(in))
    val name = WritableUtils.readString(in)
    val offset = in.readLong()
    val length = in.readLong()
    val sha = WritableUtils.readString(in)
    val bytes = new Array[Byte](WritableUtils.readVInt(in))
    in.readFully(bytes)
    val complete = in.readBoolean()
    current = Chunk(kind, name, offset, length, sha, bytes, complete)

/** DBLP XML input format: key = absolute byte offset of the chunk, value = the chunk. Splittable
  * only when the file is not compressed; the reader synchronises on record start tags
  * ([[DblpRecordScanner]]).
  */
class DblpRecordInputFormat extends FileInputFormat[LongWritable, DblpChunk]:
  override protected def isSplitable(context: JobContext, file: Path): Boolean =
    new CompressionCodecFactory(context.getConfiguration).getCodec(file) == null

  override def createRecordReader(
      split: InputSplit,
      context: TaskAttemptContext
  ): RecordReader[LongWritable, DblpChunk] =
    new DblpRecordReader

final class DblpRecordReader extends RecordReader[LongWritable, DblpChunk]:
  private var scanner: Option[DblpRecordScanner] = None
  private var stream: Option[InputStream] = None
  private var splitStart = 0L
  private var splitEnd = 0L
  private val key = new LongWritable()
  private val value = new DblpChunk

  override def initialize(split: InputSplit, context: TaskAttemptContext): Unit =
    val fileSplit = split.asInstanceOf[FileSplit]
    val conf = context.getConfiguration
    val tc = TaskConf.read(conf)
    val charset =
      tc.charset.getOrElse(throw new IOException("DBLP input charset is not configured"))
    val path = fileSplit.getPath
    val fs = path.getFileSystem(conf)
    val codec = Option(new CompressionCodecFactory(conf).getCodec(path))
    def open(): InputStream = codec match
      case Some(c) => c.createInputStream(fs.open(path))
      case None    => fs.open(path)
    val prologStream = open()
    val prolog =
      try DblpProlog.read(prologStream, tc.limits.maxPrologBytes, charset)
      finally prologStream.close()
    val info = prolog.fold(err => throw new IOException(s"$path: DBLP prolog: $err"), identity)
    codec match
      case Some(_) =>
        splitStart = 0L
        splitEnd = Long.MaxValue
        stream = Some(open())
      case None =>
        splitStart = fileSplit.getStart
        splitEnd = fileSplit.getStart + fileSplit.getLength
        val in = fs.open(path)
        in.seek(splitStart)
        stream = Some(in)
    val limits = ScannerLimits(
      tc.limits.maxRecordBytes,
      tc.limits.maxGapBytes,
      math.max(1, tc.limits.excerptChars * 4)
    )
    scanner = stream.map(s => DblpRecordScanner(s, splitStart, splitEnd, info.endOffset, limits))

  override def nextKeyValue(): Boolean =
    scanner.flatMap(_.next()) match
      case Some(c) =>
        key.set(c.offset)
        value.set(c)
        true
      case None => false

  override def getCurrentKey(): LongWritable = key
  override def getCurrentValue(): DblpChunk = value

  override def getProgress(): Float =
    if splitEnd == Long.MaxValue || splitEnd <= splitStart then 0.0f
    else
      val done = scanner.map(_.position).getOrElse(splitStart) - splitStart
      math.min(1.0f, done.toFloat / (splitEnd - splitStart).toFloat)

  override def close(): Unit = stream.foreach(_.close())
