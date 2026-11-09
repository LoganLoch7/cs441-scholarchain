package scholarchain.hadoop.pipeline

import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.compress.{CompressionCodecFactory, DefaultCodec, GzipCodec}
import org.apache.hadoop.util.NativeCodeLoader

import scholarchain.hadoop.TestSupport

class LocalJobConfSuite extends munit.FunSuite:

  private val scratch = TestSupport.tempDir("localjobconf-")
  private val conf = LocalJobConf.create(scratch, TestSupport.settings.limits)

  test("local framework, local file system, every work directory under the run scratch dir"):
    assertEquals(conf.get("mapreduce.framework.name"), "local")
    assertEquals(conf.get("fs.defaultFS"), "file:///")
    val s = scratch.toAbsolutePath.normalize.toString
    Vector(
      "hadoop.tmp.dir",
      "mapreduce.cluster.local.dir",
      "mapreduce.cluster.temp.dir",
      "mapreduce.jobtracker.staging.root.dir",
      "mapreduce.jobtracker.system.dir"
    ).foreach(k => assert(conf.get(k).startsWith(s), s"$k = ${conf.get(k)}"))
    assertEquals(conf.get("mapreduce.local.map.tasks.maximum"), "2")
    assertEquals(conf.get("mapreduce.local.reduce.tasks.maximum"), "2")

  test("intermediate output is compressed with DefaultCodec; job outputs are uncompressed"):
    assertEquals(conf.get("mapreduce.map.output.compress"), "true")
    assertEquals(conf.get("mapreduce.map.output.compress.codec"), classOf[DefaultCodec].getName)
    assertEquals(conf.get("mapreduce.output.fileoutputformat.compress"), "false")

  test("what is actually true in 3.4.2: ServiceLoader codecs are registered by extension anyway"):
    // io.compression.codecs lists only pure-Java codecs, yet CompressionCodecFactory also adds
    // every ServiceLoader codec, so .snappy and .lz4 DO map to Snappy/Lz4 codecs ...
    val f = new CompressionCodecFactory(conf)
    assertEquals(
      Option(f.getCodec(new Path("/x/a.snappy"))).map(_.getClass.getName),
      Some("org.apache.hadoop.io.compress.SnappyCodec")
    )
    assertEquals(
      Option(f.getCodec(new Path("/x/a.lz4"))).map(_.getClass.getName),
      Some("org.apache.hadoop.io.compress.Lz4Codec")
    )
    assert(f.getCodec(new Path("/x/a.gz")).isInstanceOf[GzipCodec])
    assert(f.getCodec(new Path("/x/a.deflate")).isInstanceOf[DefaultCodec])
    // ... which is why the pipeline refuses such inputs (LocalPipelineXmlSuite tests the refusal)
    assert(!LocalJobConf.allowedInputCodec(Some("org.apache.hadoop.io.compress.SnappyCodec")))
    assert(!LocalJobConf.allowedInputCodec(Some("org.apache.hadoop.io.compress.Lz4Codec")))
    assert(LocalJobConf.allowedInputCodec(None))
    assert(LocalJobConf.allowedInputCodec(Some(classOf[GzipCodec].getName)))

  test(
    "native hadoop code is not loaded in this JVM (environment fact; nothing disables the attempt)"
  ):
    // NativeCodeLoader always tries System.loadLibrary("hadoop"); it fails without libhadoop.
    assertEquals(NativeCodeLoader.isNativeCodeLoaded, false)

  test("io.native.lib.available is not set (it does not choose the zlib implementation in 3.4.2)"):
    assert(
      !LocalJobConf
        .entries(scratch, TestSupport.settings.limits)
        .exists(_._1 == "io.native.lib.available")
    )
