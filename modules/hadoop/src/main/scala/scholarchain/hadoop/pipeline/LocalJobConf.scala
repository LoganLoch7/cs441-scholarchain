package scholarchain.hadoop.pipeline

import java.nio.file.Path

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.io.compress.{BZip2Codec, DefaultCodec, GzipCodec}

/** The local MapReduce configuration: LocalJobRunner on the local file system, every Hadoop work
  * directory under the run's own scratch directory, and pure-Java compression codecs only.
  *
  * Verified against the hadoop-client-api 3.4.2 bytecode (javap):
  *   - `NativeCodeLoader`'s static initialiser ALWAYS attempts `System.loadLibrary("hadoop")`; no
  *     configuration key prevents the attempt. Without libhadoop on java.library.path it fails, and
  *     `isNativeCodeLoaded` is false (asserted by LocalJobConfSuite, an environment fact).
  *   - `ZlibFactory.isNativeZlibLoaded(conf)` ignores its configuration and returns a static flag
  *     set from NativeCodeLoader, so `io.native.lib.available` does NOT select the zlib
  *     implementation in 3.4.2. It is therefore NOT set here. When native code is not loaded,
  *     DefaultCodec and GzipCodec use the built-in java.util.zip deflater and inflater.
  *   - `CompressionCodecFactory.getCodecClasses` ALWAYS adds every codec registered through
  *     `ServiceLoader` (hadoop-client-api registers Snappy, Lz4, ZStandard, ...) to the classes in
  *     `io.compression.codecs`. Setting `io.compression.codecs` therefore does NOT stop a `.snappy`
  *     or `.lz4` file from being decoded with those codecs. The real guards are: the intermediate
  *     (map output) codec is DefaultCodec, job outputs are uncompressed, and [[LocalPipeline]]
  *     refuses EVERY compressed seed input (any file whose extension selects a codec): local runs
  *     read uncompressed inputs only. [[allowedInputCodec]] additionally names the pure-Java codecs
  *     (Default/Gzip/BZip2) that a later, non-local reader could accept.
  */
object LocalJobConf:
  val MapOutputCodec: String = classOf[DefaultCodec].getName
  val Codecs: Vector[String] =
    Vector(classOf[DefaultCodec].getName, classOf[GzipCodec].getName, classOf[BZip2Codec].getName)

  /** Whether an input with this codec (None = uncompressed) may be read: pure-Java codecs only. */
  def allowedInputCodec(codecClassName: Option[String]): Boolean =
    codecClassName.forall(Codecs.contains)

  /** Keys set by [[create]] (for the report and tests). */
  def entries(scratch: Path, limits: HadoopLimits): Vector[(String, String)] =
    val s = scratch.toAbsolutePath.normalize
    Vector(
      "fs.defaultFS" -> "file:///",
      "mapreduce.framework.name" -> "local",
      "hadoop.tmp.dir" -> s.resolve("hadoop-tmp").toString,
      "mapreduce.cluster.local.dir" -> s.resolve("local").toString,
      "mapreduce.cluster.temp.dir" -> s.resolve("temp").toString,
      "mapreduce.jobtracker.staging.root.dir" -> s.resolve("staging").toString,
      "yarn.app.mapreduce.am.staging-dir" -> s.resolve("staging").toString,
      "mapreduce.jobtracker.system.dir" -> s.resolve("system").toString,
      "mapreduce.local.map.tasks.maximum" -> limits.maxLocalMaps.toString,
      "mapreduce.local.reduce.tasks.maximum" -> limits.maxLocalReduces.toString,
      "mapreduce.job.reduces" -> limits.reducers.toString,
      "mapreduce.task.io.sort.mb" -> "32",
      "mapreduce.map.output.compress" -> "true",
      "mapreduce.map.output.compress.codec" -> MapOutputCodec,
      "io.compression.codecs" -> Codecs.mkString(","),
      "mapreduce.output.fileoutputformat.compress" -> "false",
      "hadoop.security.authentication" -> "simple",
      "hadoop.security.group.mapping" -> "org.apache.hadoop.security.NullGroupsMapping",
      "mapreduce.job.emit-timeline-data" -> "false",
      "mapreduce.fileoutputcommitter.marksuccessfuljobs" -> "true",
      "mapreduce.fileoutputcommitter.algorithm.version" -> "1",
      "mapreduce.map.speculative" -> "false",
      "mapreduce.reduce.speculative" -> "false",
      "mapreduce.job.maps" -> "1"
    ) ++ limits.splitMaxBytes.toVector.map(v =>
      "mapreduce.input.fileinputformat.split.maxsize" -> v.toString
    )

  def create(scratch: Path, limits: HadoopLimits): Configuration =
    val conf = new Configuration()
    entries(scratch, limits).foreach((k, v) => conf.set(k, v))
    conf
