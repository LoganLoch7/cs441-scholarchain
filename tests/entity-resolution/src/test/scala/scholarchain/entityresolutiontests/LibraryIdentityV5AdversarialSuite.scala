package scholarchain.entityresolutiontests

import java.io.FileOutputStream
import java.lang.management.ManagementFactory
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.util.jar.{JarEntry, JarOutputStream}

import scala.jdk.CollectionConverters.*
import scala.util.Using

import scholarchain.core.id.{CodePointOrder, Hashing}
import scholarchain.entityresolution.resolve.{CodeIdentity, LoaderLayer}

// ER-9 H9-A1 / ER-9c (SPEC 27.3, 27.9), independent adversarial coverage of the er-code-digest-v6
// LIBRARY digest (v5 library roots plus the v6 rest: keys), the v6 JVM-option refusal and the
// recorded-only JVM-arguments digest,
// through the public analysis API (libraryRootKey, libraryRoots, runningLayout), in the forked test
// JVM. Extra library roots are test-built jars and directories in temp directories only (written
// with java.util.jar); the jars imitate a previously omitted dependency (upickle-core / geny /
// upack). Symbolic links are created only inside temp directories.
class LibraryIdentityV5AdversarialSuite extends munit.FunSuite:
  private val rev = "fedcba9876543210fedcba9876543210fedcba98"

  private def right[A](e: Either[?, A]): A = e match
    case Right(a)  => a
    case Left(err) => throw IllegalStateException(err.toString)

  private lazy val running: CodeIdentity = right(CodeIdentity.current(rev, "clean"))
  private lazy val roots: (Vector[Path], Vector[Path]) = right(CodeIdentity.runningRoots())
  private def moduleLoader: ClassLoader = classOf[CodeIdentity].getClassLoader

  // SPEC 27.9 (er-code-digest-v6): er-code-digest-v6/library-roots over the SORTED keys of every
  // library root AND the `rest:` key of every module / core root (v5 hashed library roots only,
  // under the tag er-code-digest-v5/library-roots)
  private def libraryDigest(keys: Vector[String]): String =
    Hashing.digest("er-code-digest-v6/library-roots", keys.sorted(using CodePointOrder.ordering)*)

  private def libRoots(layers: Vector[LoaderLayer]): Vector[(Path, String)] =
    right(CodeIdentity.libraryRoots(layers, roots._1, roots._2))

  // the rest: keys of the running module and core roots (independent of any extra root)
  private lazy val restKeys: Vector[String] =
    (roots._1 ++ roots._2).distinct.flatMap(r =>
      right(CodeIdentity.restOfRootKey(moduleLoader, r)).toVector
    )

  private def layersWith(extra: Path*): (URLClassLoader, Vector[LoaderLayer]) =
    val l = URLClassLoader(extra.map(_.toUri.toURL).toArray, moduleLoader)
    (l, right(CodeIdentity.loaderChain(l)))

  private def digestWith(extra: Path*): String =
    val (l, layers) = layersWith(extra*)
    try libraryDigest(libRoots(layers).map(_._2) ++ restKeys)
    finally l.close()

  private def jar(name: String, files: Vector[(String, String)]): Path =
    val p = Files.createTempDirectory("et-lib5-jar").resolve(name)
    Using.resource(JarOutputStream(FileOutputStream(p.toFile))) { j =>
      files.foreach { (n, s) =>
        j.putNextEntry(JarEntry(n))
        j.write(s.getBytes(UTF_8))
        j.closeEntry()
      }
    }
    p

  private def dir(files: Vector[(String, String)]): Path =
    val root = Files.createTempDirectory("et-lib5-dir")
    files.foreach { (n, s) =>
      val p = root.resolve(n)
      Files.createDirectories(p.getParent)
      Files.write(p, s.getBytes(UTF_8))
    }
    root

  private val omitted = Vector("upickle/core/EtOmittedProbe.class" -> "bytes-1")

  // ------------------------------------------------------------------ the running layout

  test("the running identity is v6 and its library digest is the v6 formula over the layout") {
    assert(running.method.startsWith("er-code-digest-v6:"), running.method)
    val layout = right(CodeIdentity.runningLayout())
    val libs = layout.filter(_._1 == "library")
    val rests = layout.filter(_._1 == "rest")
    assert(libs.nonEmpty, layout)
    assertEquals(libraryDigest((libs ++ rests).map(_._3)), running.libraryDigest)
    // the v5 formula (library roots only, v5 tag) is no longer the running digest
    val v5 = Hashing.digest(
      "er-code-digest-v5/library-roots",
      libs.map(_._3).sorted(using CodePointOrder.ordering)*
    )
    assertNotEquals(v5, running.libraryDigest)
    libs.foreach((_, p, k) =>
      assertEquals(right(CodeIdentity.libraryRootKey(Paths.get(p))), Some(k))
    )
    // every root that is neither a module nor a core root is a library root; rest: keys belong
    // to module or core roots only
    val modCore = layout.filter(x => x._1 == "module" || x._1 == "core").map(_._2).toSet
    assert(libs.forall(x => !modCore(x._2)), layout)
    assert(rests.forall(x => modCore(x._2) && x._3.startsWith("rest:")), rests)
    assertEquals(rests.map(_._3).sorted, restKeys.sorted)
    // the test JVM's test-classes root holds test-engineer classes outside both prefixes
    assert(rests.nonEmpty, "the test-classes root has no rest: key")
  }

  test("previously omitted runtime dependencies (upickle-core, geny, upack) are hashed") {
    val libs = right(CodeIdentity.runningLayout()).filter(_._1 == "library").map(_._2)
    Vector("upickle-core", "geny", "upack", "upickle-implicits").foreach { n =>
      assert(libs.exists(p => Paths.get(p).getFileName.toString.startsWith(n)), s"$n: $libs")
    }
  }

  test("the JDK is not hashed; it is recorded for information only") {
    val javaHome = Paths.get(System.getProperty("java.home")).toAbsolutePath.normalize
    val libs = right(CodeIdentity.runningLayout()).filter(_._1 == "library").map(_._2)
    libs.foreach(p => assert(!Paths.get(p).startsWith(javaHome), s"JDK path hashed: $p"))
    assert(CodeIdentity.jdkDescription.contains(System.getProperty("java.runtime.version")))
  }

  test("v1 to v5 identities, even with the current digests, are refused") {
    CodeIdentity.RetiredMethodIds.foreach { m =>
      assert(CodeIdentity.runningFindings(running.copy(method = m + ": text")).nonEmpty, m)
    }
    assert(CodeIdentity.RetiredMethodIds.contains("er-code-digest-v4"))
    assert(CodeIdentity.RetiredMethodIds.contains("er-code-digest-v5"))
    val other = running.copy(libraryDigest = "e" * 64)
    assert(CodeIdentity.runningFindings(other).exists(_.contains("libraries")), "forged libraries")
  }

  // ------------------------------------------------------------------ root keys

  test("a jar root key is the sha256 of its bytes: location independent, byte sensitive") {
    val a = jar("upickle-core_3-9.9.9.jar", omitted)
    val key = right(CodeIdentity.libraryRootKey(a))
    assertEquals(key, Some("jar:" + Hashing.sha256Hex(Files.readAllBytes(a))))
    // the same bytes at another path and name
    val moved = Files.createTempDirectory("et-lib5-moved").resolve("copy-elsewhere.jar")
    Files.copy(a, moved)
    assertEquals(right(CodeIdentity.libraryRootKey(moved)), key)
    // one changed entry byte
    val b = jar("upickle-core_3-9.9.9.jar", Vector(omitted.head._1 -> "bytes-2"))
    assertNotEquals(right(CodeIdentity.libraryRootKey(b)), key)
  }

  test("a directory root is keyed by its entries; an empty directory has no key") {
    val files = Vector("geny/EtProbe.class" -> "g1", "geny/sub/Other.class" -> "g2")
    val d1 = dir(files)
    val d2 = dir(files)
    val k1 = right(CodeIdentity.libraryRootKey(d1))
    assert(k1.exists(_.startsWith("dir:")), k1)
    assertEquals(right(CodeIdentity.libraryRootKey(d2)), k1, "location changed the key")
    Files.write(d2.resolve("geny/sub/Other.class"), "g3".getBytes(UTF_8))
    assertNotEquals(right(CodeIdentity.libraryRootKey(d2)), k1, "changed bytes, same key")
    val d3 = dir(files :+ ("geny/Added.class" -> "g4"))
    assertNotEquals(right(CodeIdentity.libraryRootKey(d3)), k1, "an added file, same key")
    val renamed = dir(Vector("geny/EtProbe2.class" -> "g1", "geny/sub/Other.class" -> "g2"))
    assertNotEquals(right(CodeIdentity.libraryRootKey(renamed)), k1, "a renamed entry, same key")
    val empty = Files.createTempDirectory("et-lib5-empty")
    Files.createDirectories(empty.resolve("a/b"))
    assertEquals(right(CodeIdentity.libraryRootKey(empty)), None)
    val missing = empty.resolve("no-such.jar")
    assertEquals(right(CodeIdentity.libraryRootKey(missing)), None)
  }

  test("symbolic-link library roots and links inside a library directory are refused") {
    val target = jar("geny_3-9.9.9.jar", omitted)
    val linkDir = Files.createTempDirectory("et-lib5-link")
    val link = linkDir.resolve("linked.jar")
    Files.createSymbolicLink(link, target)
    assert(CodeIdentity.libraryRootKey(link).isLeft, "a symlinked jar root was keyed")
    val d = dir(Vector("geny/EtProbe.class" -> "g1"))
    Files.createSymbolicLink(d.resolve("geny/Linked.class"), target)
    assert(CodeIdentity.libraryRootKey(d).isLeft, "a link inside a library directory was keyed")
  }

  // ------------------------------------------------------------------ the digest over a chain

  test("an extra dependency jar on the chain is hashed; changing or adding one changes it") {
    val base = digestWith()
    assertEquals(base, running.libraryDigest, "the analysis over the running chain differs")
    val a = jar("upickle-core_3-9.9.9.jar", omitted)
    val withA = digestWith(a)
    assertNotEquals(withA, base, "an extra dependency jar is not in the library digest")
    val (l, layers) = layersWith(a)
    try
      val keys = libRoots(layers)
      assert(keys.exists(_._1 == a.toAbsolutePath.normalize), keys.map(_._1))
    finally l.close()
    // changed bytes
    val a2 = jar("upickle-core_3-9.9.9.jar", Vector(omitted.head._1 -> "bytes-2"))
    assertNotEquals(digestWith(a2), withA, "changed jar bytes, same library digest")
    // identical bytes at another path: same digest
    val moved = Files.createTempDirectory("et-lib5-moved2").resolve("renamed-dependency.jar")
    Files.copy(a, moved)
    assertEquals(digestWith(moved), withA, "the library digest depends on the jar location")
    // adding a second jar
    val g = jar("geny_3-9.9.9.jar", Vector("geny/EtGeny.class" -> "geny-bytes"))
    assertNotEquals(digestWith(a, g), withA, "an added jar did not change the library digest")
    // a library directory root is keyed by entries, not location
    val d1 = dir(Vector("upack/EtUpack.class" -> "u1"))
    val d2 = dir(Vector("upack/EtUpack.class" -> "u1"))
    assertEquals(digestWith(d1), digestWith(d2))
    assertNotEquals(digestWith(d1), base)
  }

  test("a symbolic-link root on the chain fails the library analysis closed") {
    val target = jar("upack_3-9.9.9.jar", omitted)
    val link = Files.createTempDirectory("et-lib5-chainlink").resolve("upack-link.jar")
    Files.createSymbolicLink(link, target)
    val l = URLClassLoader(Array(link.toUri.toURL), moduleLoader)
    try
      val r =
        CodeIdentity.loaderChain(l).flatMap(ls => CodeIdentity.libraryRoots(ls, roots._1, roots._2))
      assert(r.isLeft, s"a symlinked library root was accepted: $r")
    finally l.close()
  }

  test("the analysis identity over a non-supported chain is never the running identity") {
    val a = right(CodeIdentity.analysisIdentity(rev, "clean"))
    // v6: the analysis identity carries no JVM-arguments digest (informational, never compared),
    // so the two agree on everything that is compared
    assertEquals(a.comparable, running.comparable, "in the supported forked chain both must agree")
    val l = URLClassLoader(Array.empty[java.net.URL], moduleLoader)
    try
      val layers = right(CodeIdentity.loaderChain(l))
      assertNotEquals(layers.map(_.loaderClass), CodeIdentity.SupportedChain)
    finally l.close()
  }

  // ------------------------------------------------------------------ v6: rest of module / core roots

  test("v6 rest: a stray non-prefix class in a module or core root is hashed") {
    val mod = "scholarchain/entityresolution/etprobe/Probe.class" -> "module-bytes"
    val onlyPrefix = dir(Vector(mod, "scholarchain/core/etprobe/Core.class" -> "core-bytes"))
    val l0 = URLClassLoader(Array(onlyPrefix.toUri.toURL), moduleLoader)
    try assertEquals(right(CodeIdentity.restOfRootKey(l0, onlyPrefix)), None)
    finally l0.close()
    // a lookalike prefix is NOT the module prefix
    val stray = Vector(mod, "scholarchain/entityresolutionx/Evil.class" -> "stray-1")
    def key(files: Vector[(String, String)]): Option[String] =
      val d = dir(files)
      val l = URLClassLoader(Array(d.toUri.toURL), moduleLoader)
      try right(CodeIdentity.restOfRootKey(l, d))
      finally l.close()
    val k1 = key(stray)
    assert(k1.exists(_.startsWith("rest:")), k1)
    assertEquals(key(stray), k1, "the rest: key depends on the root location")
    assertNotEquals(key(stray.updated(1, stray(1)._1 -> "stray-2")), k1, "changed stray bytes")
    assertNotEquals(key(stray :+ ("other/Second.class" -> "x")), k1, "an added stray file")
    // the module files themselves are not part of the rest: key
    assertEquals(key(stray.updated(0, mod._1 -> "module-bytes-2")), k1)
    // the same stray file in a jar root
    val j = jar("module-copy.jar", stray)
    val lj = URLClassLoader(Array(j.toUri.toURL), moduleLoader)
    try assertEquals(right(CodeIdentity.restOfRootKey(lj, j)), k1, "jar vs directory")
    finally lj.close()
  }

  test("v6 rest: a stray class that shadows a class on the classpath is refused") {
    val shadow = "munit/FunSuite.class"
    assert(moduleLoader.getResource(shadow) != null, "precondition: munit is on the classpath")
    val d = dir(Vector("scholarchain/entityresolution/etprobe/P.class" -> "m", shadow -> "evil"))
    val l = URLClassLoader(Array(d.toUri.toURL), moduleLoader)
    try
      val r = CodeIdentity.restOfRootKey(l, d)
      assert(r.isLeft, s"a shadowing stray class was hashed instead of refused: $r")
    finally l.close()
  }

  // ------------------------------------------------------------------ v6: JVM options

  test("v6: JVM options that change code outside the classpath are refused") {
    val refused = Vector(
      "-javaagent:/et/secret/agent.jar=opt",
      "-agentlib:jdwp=transport=dt_socket",
      "-agentpath:/et/secret/libagent.so",
      "--patch-module=java.base=/et/secret/patch",
      "--patch-module",
      "-Xbootclasspath/a:/et/secret/boot.jar",
      "-Xbootclasspath:/et/secret",
      "--module-path=/et/secret/mods",
      "--module-path",
      "-p",
      "--upgrade-module-path=/et/secret/up",
      "-Djava.system.class.loader=et.EvilLoader"
    )
    refused.foreach { a =>
      val f = CodeIdentity.jvmArgumentFindings(Vector("-Xmx1g", a))
      assertEquals(f.size, 1, s"$a: $f")
      assert(!f.head.contains("/et/secret"), s"a finding reveals the option value: $f")
    }
    val allowed = Vector(
      "-Xmx1g",
      "-Xss4m",
      "-Djava.io.tmpdir=/tmp/et",
      "-Dfile.encoding=UTF-8",
      "-XX:+UseG1GC",
      "-pinned",
      "--add-opens=java.base/java.lang=ALL-UNNAMED"
    )
    assertEquals(CodeIdentity.jvmArgumentFindings(allowed), Vector.empty)
    // the forked test JVM uses none of them
    val now = ManagementFactory.getRuntimeMXBean.getInputArguments.asScala.toVector
    assertEquals(CodeIdentity.jvmArgumentFindings(now), Vector.empty)
  }

  test("v6: the JVM-arguments digest is recorded but never compared") {
    val d = right(CodeIdentity.jvmArgumentsDigest())
    assertEquals(running.jvmArgumentsDigest, d)
    assert(d.matches("[0-9a-f]{64}"), d)
    assertNotEquals(
      CodeIdentity.jvmArgumentsDigestOf(Vector("-Xmx1g")),
      CodeIdentity.jvmArgumentsDigestOf(Vector("-Xmx2g"))
    )
    val other = running.copy(jvmArgumentsDigest = "f" * 64)
    assertEquals(CodeIdentity.runningFindings(other), Vector.empty, "the JVM digest was compared")
    assertEquals(other.comparable, running.comparable)
    assertEquals(CodeIdentity.runningFindings(running.copy(jvmArgumentsDigest = "")), Vector.empty)
  }
