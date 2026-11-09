package scholarchain.hadoop.io

import java.io.IOException

import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{BytesWritable, Text}
import org.apache.hadoop.io.compress.CompressionCodecFactory
import org.apache.hadoop.mapreduce.{InputSplit, JobContext, RecordReader, TaskAttemptContext}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, FileSplit}

import scholarchain.hadoop.pipeline.TaskConf

/** Whole-file input for single-document JSON envelopes (SPARQL results JSON, API responses). Never
  * split; key = the file path (URI string), value = all of its bytes. A file larger than
  * `maxEnvelopeBytes`, or a compressed file, fails the task: the driver checks the same limits
  * before submission, so this is a second, fail-closed guard.
  */
class JsonEnvelopeInputFormat extends FileInputFormat[Text, BytesWritable]:
  override protected def isSplitable(context: JobContext, file: Path): Boolean = false

  override def createRecordReader(
      split: InputSplit,
      context: TaskAttemptContext
  ): RecordReader[Text, BytesWritable] =
    new JsonEnvelopeRecordReader

final class JsonEnvelopeRecordReader extends RecordReader[Text, BytesWritable]:
  private val key = new Text()
  private val value = new BytesWritable()
  private var pending: Option[(String, Array[Byte])] = None
  private var finished = false

  override def initialize(split: InputSplit, context: TaskAttemptContext): Unit =
    val fileSplit = split.asInstanceOf[FileSplit]
    val conf = context.getConfiguration
    val max = TaskConf.read(conf).limits.maxEnvelopeBytes
    val path = fileSplit.getPath
    if new CompressionCodecFactory(conf).getCodec(path) != null then
      throw new IOException(s"$path: compressed JSON envelopes are not supported")
    val fs = path.getFileSystem(conf)
    val length = fs.getFileStatus(path).getLen
    if length > max then
      throw new IOException(s"$path: $length bytes exceeds maxEnvelopeBytes $max")
    val in = fs.open(path)
    val bytes =
      try in.readNBytes(max + 1)
      finally in.close()
    if bytes.length > max then throw new IOException(s"$path: exceeds maxEnvelopeBytes $max")
    pending = Some(path.toUri.toString -> bytes)

  override def nextKeyValue(): Boolean =
    pending match
      case Some((p, bytes)) =>
        key.set(p)
        value.set(bytes, 0, bytes.length)
        pending = None
        true
      case None =>
        finished = true
        false

  override def getCurrentKey(): Text = key
  override def getCurrentValue(): BytesWritable = value
  override def getProgress(): Float = if finished then 1.0f else 0.0f
  override def close(): Unit = ()
