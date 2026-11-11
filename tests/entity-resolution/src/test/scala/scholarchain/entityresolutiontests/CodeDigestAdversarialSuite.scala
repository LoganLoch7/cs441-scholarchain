package scholarchain.entityresolutiontests

import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scholarchain.core.id.{CodePointOrder, Hashing}
import scholarchain.core.validation.Normalize
import scholarchain.entityresolution.resolve.CodeIdentity
import scholarchain.entityresolutiontests.ErKit.*

// ER-5 human ruling (SPEC 24.1): the code identity er-code-digest-v2 binds the running module, the
// whole scholarchain/core tree and the runtime libraries, located from the loaded classes. Copies
// of the compiled core tree are written to temp directories only; nothing in the build is touched.
class CodeDigestAdversarialSuite extends munit.FunSuite:
  private val corePrefix = "scholarchain/core/"

  private def codeSource(cls: Class[?]): Path =
    Paths.get(cls.getProtectionDomain.getCodeSource.getLocation.toURI)

  private def anchorRoots: Vector[Path] =
    CodeIdentity.CoreAnchors
      .map(n => codeSource(Class.forName(n, false, getClass.getClassLoader)))
      .distinct

  private lazy val coreRoot: Path = codeSource(Normalize.getClass)

  private lazy val coreFiles: Vector[(String, Array[Byte])] =
    right(CodeIdentity.filesAt(coreRoot, corePrefix))

  // a copy of the running core tree, optionally altered
  private def copy(files: Vector[(String, Array[Byte])]): Path =
    val root = Files.createTempDirectory("et-core-copy")
    files.foreach { (name, bytes) =>
      val p = root.resolve(name)
      Files.createDirectories(p.getParent)
      Files.write(p, bytes)
    }
    root

  private def flipped(name: String): Vector[(String, Array[Byte])] =
    assert(coreFiles.exists(_._1 == name), s"precondition: $name is a hashed core file")
    coreFiles.map { (n, b) =>
      if n != name then n -> b
      else
        val c = b.clone()
        c(c.length / 2) = (c(c.length / 2) ^ 0x01).toByte
        n -> c
    }

  private lazy val baseline: String = right(CodeIdentity.coreDigestAt(copy(coreFiles)))

  test("the running core digest is computed from the code sources of the loaded core classes") {
    val parts = anchorRoots.map(r => right(CodeIdentity.coreDigestAt(r)))
    val expected =
      Hashing.digest("er-code-digest-v2/core-roots", parts.sorted(using CodePointOrder.ordering)*)
    assertEquals(CodeIdentity.coreCodeDigest(), Right(expected))
  }

  test("an exact copy of the core tree digests equally") {
    assertEquals(CodeIdentity.coreDigestAt(coreRoot), Right(baseline))
  }

  test("one changed byte in a core class (normalisation, features, folding, rules) changes it") {
    Vector(
      "scholarchain/core/validation/Normalize$.class",
      "scholarchain/core/blocking/CandidateFeatures$.class",
      "scholarchain/core/blocking/NameFold$.class",
      "scholarchain/core/validation/IdentifierRules$.class"
    ).foreach { name =>
      val altered = right(CodeIdentity.coreDigestAt(copy(flipped(name))))
      assertNotEquals(altered, baseline, s"$name changed but the core digest did not")
    }
  }

  test("removing or adding a core file changes the core digest") {
    val removed = coreFiles.filterNot(_._1 == "scholarchain/core/blocking/Similarity$.class")
    assertEquals(removed.size, coreFiles.size - 1, "precondition")
    assertNotEquals(right(CodeIdentity.coreDigestAt(copy(removed))), baseline)
    val added = coreFiles :+ ("scholarchain/core/Extra.class" -> Array[Byte](1, 2, 3))
    assertNotEquals(right(CodeIdentity.coreDigestAt(copy(added))), baseline)
  }

  // ER-7 (SPEC 25.4, er-code-digest-v3): the configuration-resource digest is a fourth binding
  test("an identity is the running code only if the method and all four digests match") {
    val running = right(CodeIdentity.current(codeRevision, "clean"))
    assert(CodeIdentity.runningFindings(running).isEmpty, CodeIdentity.runningFindings(running))
    val variants = Vector(
      "module" -> running.copy(moduleCodeDigest = "1" * 64),
      "core" -> running.copy(coreCodeDigest = "2" * 64),
      "libraries" -> running.copy(libraryDigest = "3" * 64),
      "config resources" -> running.copy(configResourceDigest = "4" * 64),
      "no config digest" -> running.copy(configResourceDigest = ""),
      "no core digest (v1 record)" -> running.copy(coreCodeDigest = ""),
      "method v1" -> running.copy(method = "er-code-digest-v1: module only"),
      "method v2" -> running.copy(method = "er-code-digest-v2: module, core, libraries")
    )
    variants.foreach((why, c) => assert(CodeIdentity.runningFindings(c).nonEmpty, why))
    assert(running.coreCodeDigest.nonEmpty && running.libraryDigest.nonEmpty, running)
    assert(running.configResourceDigest.nonEmpty, running)
  }

  // ------------------------------------------------------------------ class shadowing (v3)

  private def loaderOf(roots: Path*): URLClassLoader =
    URLClassLoader(roots.map(_.toUri.toURL).toArray, null)

  private val normalizeClass = "scholarchain/core/validation/Normalize$.class"

  private lazy val duplicate: Path = copy(coreFiles.filter(_._1 == normalizeClass))

  test("control: the running core classes resolve to exactly one location in their tree") {
    val names = coreFiles.map(_._1)
    assertEquals(CodeIdentity.shadowingFindings(loaderOf(coreRoot), coreRoot, names), Vector.empty)
  }

  test("an identical core class in a second classpath location (before or after) is shadowing") {
    val names = Vector(normalizeClass)
    val before = CodeIdentity.shadowingFindings(loaderOf(duplicate, coreRoot), coreRoot, names)
    assert(before.nonEmpty, "a duplicate before the hashed tree passed")
    val after = CodeIdentity.shadowingFindings(loaderOf(coreRoot, duplicate), coreRoot, names)
    assert(after.nonEmpty, "a duplicate after the hashed tree passed")
    val outside = CodeIdentity.shadowingFindings(loaderOf(duplicate), coreRoot, names)
    assert(outside.nonEmpty, "a class resolving only outside the hashed tree passed")
  }

  test("a shadowed module class is shadowing too") {
    val moduleRoot = codeSource(classOf[CodeIdentity])
    val name = "scholarchain/entityresolution/resolve/Scorer$.class"
    val files = right(CodeIdentity.filesAt(moduleRoot, "scholarchain/entityresolution/"))
    val dup = copy(files.filter(_._1 == name))
    assert(Files.exists(dup.resolve(name)), "precondition: Scorer$ is a hashed module class")
    val found = CodeIdentity.shadowingFindings(loaderOf(dup, moduleRoot), moduleRoot, Vector(name))
    assert(found.nonEmpty, found)
  }

  // ------------------------------------------------------------------ configuration resources

  private def confDir(text: String): Path =
    val d = Files.createTempDirectory("et-conf")
    Files.write(d.resolve("reference.conf"), text.getBytes(StandardCharsets.UTF_8))
    d

  test("the running config digest is that of core's ConfigLoader class loader") {
    val loader = Class.forName("scholarchain.core.config.ConfigLoader$").getClassLoader
    assertEquals(CodeIdentity.configResourceDigest(), CodeIdentity.configResourcesDigestOf(loader))
  }

  test("a changed, added or reordered reference.conf changes the config-resource digest") {
    val a = confDir("scholarchain.x = 1\n")
    val b = confDir("scholarchain.x = 2\n")
    def digest(roots: Path*) = right(CodeIdentity.configResourcesDigestOf(loaderOf(roots*)))
    assertEquals(digest(a), digest(confDir("scholarchain.x = 1\n")), "control: same bytes")
    assertNotEquals(digest(a), digest(b), "a changed value")
    assertNotEquals(digest(a), digest(a, b), "an added copy")
    assertNotEquals(digest(a, b), digest(b, a), "another merge order")
  }
