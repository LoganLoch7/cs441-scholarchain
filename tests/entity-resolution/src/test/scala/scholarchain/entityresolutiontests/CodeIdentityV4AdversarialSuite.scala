package scholarchain.entityresolutiontests

import java.io.FileOutputStream
import java.net.{URL, URLClassLoader}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.jar.{JarEntry, JarOutputStream}

import scala.util.Using

import scholarchain.core.id.{CodePointOrder, Hashing}
import scholarchain.entityresolution.resolve.CodeIdentity

// ER-8 H8-A1 (SPEC 26.4), independent adversarial coverage of `er-code-digest-v4` in the FORKED
// test JVM, through the public CodeIdentity API only. Extra classpath roots are built by this
// suite in temp directories (class directories and jars written with java.util.jar; no file
// outside the temp directories is written). The running identity itself is computed from the
// module's own class loader, which a test cannot replace; for loaders a test builds, the public
// building blocks (loaderChain, treeRoots, digestAt, shadowingFindings, configResourcesDigestOf)
// are exercised, and the combination formula of SPEC 26.4 step 4 is cross-checked against the
// running digest so the building blocks are known to be the ones the identity uses.
class CodeIdentityV4AdversarialSuite extends munit.FunSuite:
  private val rev = "fedcba9876543210fedcba9876543210fedcba98"
  private val Mod = CodeIdentity.ModulePrefix
  private val probeName = Mod + "etprobe/EtExtraProbe.class"

  private def right[A](e: Either[?, A]): A = e match
    case Right(a)  => a
    case Left(err) => throw IllegalStateException(err.toString)

  private lazy val running: CodeIdentity = right(CodeIdentity.current(rev, "clean"))

  private def moduleLoader: ClassLoader = classOf[CodeIdentity].getClassLoader

  // SPEC 26.4 step 4: one module root -> that root's digest; several -> combined (v4)
  private def combined(roots: Vector[Path]): String =
    val parts =
      roots.map(r => right(CodeIdentity.digestAt(r))).sorted(using CodePointOrder.ordering)
    if parts.size == 1 then parts.head
    else Hashing.digest("er-code-digest-v4/module-roots", parts*)

  private def dirRoot(files: Vector[(String, Array[Byte])]): Path =
    val root = Files.createTempDirectory("et-cd4-dir")
    files.foreach { (n, b) =>
      val p = root.resolve(n)
      Files.createDirectories(p.getParent)
      Files.write(p, b)
    }
    root

  private def jarRoot(files: Vector[(String, Array[Byte])]): Path =
    val p = Files.createTempDirectory("et-cd4-jar").resolve("extra.jar")
    Using.resource(JarOutputStream(FileOutputStream(p.toFile))) { j =>
      files.foreach { (n, b) =>
        j.putNextEntry(JarEntry(n))
        j.write(b)
        j.closeEntry()
      }
    }
    p

  private def bytes(s: String): Array[Byte] = s.getBytes(UTF_8)

  // an exact java.net.URLClassLoader over `roots`, parented by the module's own loader, so its
  // chain is [URLClassLoader, the forked JDK chain]
  private def urlLoader(roots: Path*): URLClassLoader =
    URLClassLoader(roots.map(_.toUri.toURL).toArray, moduleLoader)

  private def layersOf(l: ClassLoader) = right(CodeIdentity.loaderChain(l))

  // ------------------------------------------------------------------ the running identity

  test("forked runtime: the loader chain is AppClassLoader > PlatformClassLoader > bootstrap") {
    val chain = layersOf(moduleLoader).map(_.loaderClass)
    assertEquals(
      chain,
      Vector(CodeIdentity.AppLoaderClass, CodeIdentity.PlatformLoaderClass, "bootstrap"),
      "the tests do not run in the forked JDK layout (BE-8)"
    )
  }

  // ER-9c (SPEC 27.9): the running method is er-code-digest-v6 (v1-v5 retired); the module and
  // core digests keep the v4 definitions tested below
  test("forked runtime: the running identity is v6 and verifies against itself") {
    assert(running.method.startsWith("er-code-digest-v6:"), running.method)
    assertEquals(CodeIdentity.runningFindings(running), Vector.empty)
    Vector(
      running.moduleCodeDigest,
      running.coreCodeDigest,
      running.libraryDigest,
      running.configResourceDigest
    ).foreach(d => assert(d.matches("[0-9a-f]{64}"), d))
  }

  test("the running module digest is the v4 combination of every enumerated module root") {
    val (modRoots, coreRoots) = right(CodeIdentity.runningRoots())
    assert(modRoots.nonEmpty && coreRoots.nonEmpty)
    val treeRoots = right(CodeIdentity.treeRoots(layersOf(moduleLoader), Mod))
    assertEquals(treeRoots, modRoots)
    assertEquals(combined(modRoots), running.moduleCodeDigest)
    assertEquals(right(CodeIdentity.moduleCodeDigest()), running.moduleCodeDigest)
  }

  test("v1 to v5 identities and forged digests are refused by verification") {
    CodeIdentity.RetiredMethodIds.foreach { m =>
      val old = running.copy(method = s"$m: legacy method text")
      assert(CodeIdentity.runningFindings(old).nonEmpty, s"$m accepted")
    }
    assertEquals(
      CodeIdentity.RetiredMethodIds,
      (1 to 5).map(i => s"er-code-digest-v$i").toSet
    )
    // v4 / v5 records carrying the CURRENT digests are still refused: the method alone differs
    Vector("er-code-digest-v4", "er-code-digest-v5").foreach { m =>
      val old = running.copy(method = m + ": " + running.method.dropWhile(_ != ' '))
      assert(
        CodeIdentity.runningFindings(old).nonEmpty,
        s"a $m identity with current digests passed"
      )
    }
    val forged = Vector(
      running.copy(moduleCodeDigest = "a" * 64),
      running.copy(coreCodeDigest = "b" * 64),
      running.copy(libraryDigest = "c" * 64),
      running.copy(configResourceDigest = "d" * 64),
      running.copy(configResourceDigest = "")
    )
    forged.foreach(f => assert(CodeIdentity.runningFindings(f).nonEmpty, f.toString))
  }

  // ------------------------------------------------------------------ additional roots

  test("unique module code in an extra directory root is enumerated and changes the digest") {
    val extra = dirRoot(Vector(probeName -> bytes("probe-1")))
    val l = urlLoader(extra)
    try
      val layers = layersOf(l)
      assertEquals(layers.head.loaderClass, "java.net.URLClassLoader")
      val roots = right(CodeIdentity.treeRoots(layers, Mod))
      assert(roots.contains(extra.toAbsolutePath.normalize), s"extra root not hashed: $roots")
      assertEquals(CodeIdentity.agreementFindings(l, layers), Vector.empty)
      assertEquals(CodeIdentity.shadowingFindings(l, extra, Vector(probeName)), Vector.empty)
      val withExtra = combined(roots)
      assertNotEquals(withExtra, running.moduleCodeDigest, "extra module code is not in the digest")
      // modifying the extra code changes the digest again
      Files.write(extra.resolve(probeName), bytes("probe-2"))
      assertNotEquals(combined(roots), withExtra, "changed extra module code, same digest")
    finally l.close()
  }

  test("unique module code in an extra jar root is enumerated and changes the digest") {
    val jar1 = jarRoot(Vector(probeName -> bytes("probe-1")))
    val jar2 = jarRoot(Vector(probeName -> bytes("probe-2")))
    Vector(jar1, jar2).foreach { j =>
      val l = urlLoader(j)
      try
        val layers = layersOf(l)
        val roots = right(CodeIdentity.treeRoots(layers, Mod))
        assert(roots.contains(j.toAbsolutePath.normalize), s"extra jar not hashed: $roots")
        assertEquals(CodeIdentity.agreementFindings(l, layers), Vector.empty)
        assertNotEquals(combined(roots), running.moduleCodeDigest)
      finally l.close()
    }
    assertNotEquals(right(CodeIdentity.digestAt(jar1)), right(CodeIdentity.digestAt(jar2)))
  }

  test("identical code digests equally from a class directory and from a jar") {
    val files = Vector(
      probeName -> bytes("probe-same"),
      Mod + "etprobe/Other.class" -> bytes("other-bytes"),
      CodeIdentity.CorePrefix + "etprobe/CoreProbe.class" -> bytes("core-bytes")
    )
    val d = dirRoot(files)
    val j = jarRoot(files)
    assertEquals(CodeIdentity.digestAt(d), CodeIdentity.digestAt(j))
    assertEquals(CodeIdentity.coreDigestAt(d), CodeIdentity.coreDigestAt(j))
    // and the digest depends on the bytes
    val d2 = dirRoot(files.updated(1, Mod + "etprobe/Other.class" -> bytes("other-bytes-2")))
    assertNotEquals(CodeIdentity.digestAt(d2), CodeIdentity.digestAt(d))
  }

  test("a duplicate (shadowed) module class in an extra root is refused (directory and jar)") {
    val (modRoots, _) = right(CodeIdentity.runningRoots())
    val own = right(CodeIdentity.filesAt(modRoots.head, Mod))
    val (name, classBytes) = own.find(_._1.endsWith(".class")).get
    Vector(dirRoot(Vector(name -> classBytes)), jarRoot(Vector(name -> classBytes))).foreach { r =>
      val l = urlLoader(r)
      try
        val findings = CodeIdentity.shadowingFindings(l, modRoots.head, Vector(name))
        assert(findings.exists(_.contains("shadowing")), s"duplicate not refused: $findings")
        val inExtra = CodeIdentity.shadowingFindings(l, r, Vector(name))
        assert(inExtra.nonEmpty, s"duplicate in the extra root not refused: $inExtra")
      finally l.close()
    }
  }

  test("a configuration resource change changes the configuration resource digest") {
    val base = right(CodeIdentity.configResourcesDigestOf(moduleLoader))
    assertEquals(base, running.configResourceDigest)
    val extra = dirRoot(Vector("reference.conf" -> bytes("et.probe = 1\n")))
    val l = urlLoader(extra)
    try
      val added = right(CodeIdentity.configResourcesDigestOf(l))
      assertNotEquals(added, base, "an added reference.conf did not change the digest")
      Files.write(extra.resolve("reference.conf"), bytes("et.probe = 2\n"))
      val changed = right(CodeIdentity.configResourcesDigestOf(l))
      assertNotEquals(changed, added, "a changed reference.conf did not change the digest")
    finally l.close()
  }

  // ------------------------------------------------------------------ fail closed (item 7)

  private final class EtSubclassLoader(urls: Array[URL], parent: ClassLoader)
      extends URLClassLoader(urls, parent)

  private final class EtCustomLoader(parent: ClassLoader) extends ClassLoader(parent)

  test("a URLClassLoader SUBCLASS holding unique module code is refused") {
    val extra = dirRoot(Vector(probeName -> bytes("probe-sub")))
    val l = EtSubclassLoader(Array(extra.toUri.toURL), moduleLoader)
    try
      val r = CodeIdentity.loaderChain(l)
      assert(r.isLeft, s"a URLClassLoader subclass was enumerated: $r")
    finally l.close()
  }

  test("a non-JDK custom loader anywhere in the chain is refused") {
    val custom = EtCustomLoader(moduleLoader)
    assert(CodeIdentity.loaderChain(custom).isLeft, "custom loader at the head was enumerated")
    val extra = dirRoot(Vector(probeName -> bytes("probe-mid")))
    val l = URLClassLoader(Array(extra.toUri.toURL), custom)
    try assert(CodeIdentity.loaderChain(l).isLeft, "custom loader in the middle was enumerated")
    finally l.close()
  }

  test("a jar:-nested root and a non-file root are refused") {
    val inner = jarRoot(Vector(probeName -> bytes("probe-nested")))
    val nested = URL("jar:" + inner.toUri.toURL + "!/")
    val l1 = URLClassLoader(Array(nested), moduleLoader)
    try assert(CodeIdentity.loaderChain(l1).isLeft, "a jar: root was enumerated")
    finally l1.close()
    val l2 = URLClassLoader(Array(URL("http://127.0.0.1:9/et/")), moduleLoader)
    try assert(CodeIdentity.loaderChain(l2).isLeft, "an http: root was enumerated")
    finally l2.close()
  }

  test("a jar with multi-release scholarchain entries is refused as a module root") {
    val mr = jarRoot(
      Vector(
        probeName -> bytes("probe-mr"),
        "META-INF/versions/17/" + probeName -> bytes("probe-mr-17")
      )
    )
    val l = urlLoader(mr)
    try
      val r = CodeIdentity.loaderChain(l).flatMap(CodeIdentity.treeRoots(_, Mod))
      assert(r.isLeft, s"a multi-release scholarchain jar was hashed: $r")
    finally l.close()
  }
