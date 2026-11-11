package scholarchain.entityresolution.resolve

import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import scholarchain.core.id.Hashing
import scholarchain.entityresolution.review.ReviewFixtures.right

/** er-code-digest-v2 (ER-5, Major 2): the code identity is computed from the classes actually
  * loaded, covers core, and changes when one core class file changes.
  */
class CodeDigestSuite extends munit.FunSuite:
  private def rootOf(className: String): Path =
    Paths.get(Class.forName(className).getProtectionDomain.getCodeSource.getLocation.toURI)

  private lazy val coreRoot = rootOf("scholarchain.core.validation.Normalize$")

  /** A classpath directory holding a copy of every `scholarchain/core/` file of the running core.
    */
  private def copyOfCore(): Path =
    val d = Files.createTempDirectory("er-core-classpath")
    right(CodeIdentity.filesAt(coreRoot, "scholarchain/core/")).foreach { (n, b) =>
      val p = d.resolve(n)
      Files.createDirectories(p.getParent)
      Files.write(p, b)
    }
    d

  private def alter(dir: Path, name: String): Unit =
    val p = dir.resolve(name)
    val b = Files.readAllBytes(p)
    b(b.length - 1) = (b(b.length - 1) ^ 0x01).toByte
    Files.write(p, b)

  test("the running core digest is computed from the code source of the loaded core classes") {
    val running = right(CodeIdentity.coreCodeDigest())
    val atRoot = right(CodeIdentity.coreDigestAt(coreRoot))
    assertEquals(running, Hashing.digest("er-code-digest-v2/core-roots", atRoot))
    // every core anchor class is loaded from that one hashed code source
    CodeIdentity.CoreAnchors.foreach(a => assertEquals(rootOf(a), coreRoot, a))
    // the anchors cover every core package
    val packages = CodeIdentity.CoreAnchors.map(_.split('.')(2)).toSet
    Vector("validation", "blocking", "id", "model", "json", "config", "enums", "provenance")
      .foreach(p => assert(packages(p), p))
  }

  test("altering one core class file (normalisation or features) changes the core digest") {
    val copy = copyOfCore()
    val original = right(CodeIdentity.coreDigestAt(coreRoot))
    assertEquals(right(CodeIdentity.coreDigestAt(copy)), original, "an exact copy digests equally")
    Vector(
      "scholarchain/core/validation/Normalize$.class",
      "scholarchain/core/blocking/CandidateFeatures$.class",
      "scholarchain/core/blocking/NameFold$.class",
      "scholarchain/core/validation/IdentifierRules$.class"
    ).foreach { cls =>
      val c = copyOfCore()
      alter(c, cls)
      assertNotEquals(right(CodeIdentity.coreDigestAt(c)), original, cls)
    }
    // a removed or an added core file changes it too
    val removed = copyOfCore()
    Files.delete(removed.resolve("scholarchain/core/blocking/Similarity$.class"))
    assertNotEquals(right(CodeIdentity.coreDigestAt(removed)), original)
    val added = copyOfCore()
    Files.write(added.resolve("scholarchain/core/id/Extra.class"), Array[Byte](1, 2, 3))
    assertNotEquals(right(CodeIdentity.coreDigestAt(added)), original)
    // a directory without core code fails closed
    assert(CodeIdentity.coreDigestAt(Files.createTempDirectory("er-empty")).isLeft)
  }

  test("the module digest does not see core, the core digest does not see the module") {
    val moduleRoot = rootOf("scholarchain.entityresolution.resolve.CodeIdentity$")
    assert(CodeIdentity.digestAt(coreRoot).isLeft || moduleRoot == coreRoot)
    assert(CodeIdentity.coreDigestAt(moduleRoot).isLeft || moduleRoot == coreRoot)
  }

  test("an identity is the running code only if method and all four digests match") {
    val c = right(CodeIdentity.current("0" * 40, "dirty"))
    assertEquals(CodeIdentity.runningFindings(c), Vector.empty)
    assertEquals(CodeIdentity.runningFindings(c.copy(treeState = "clean")), Vector.empty)
    assertEquals(CodeIdentity.runningFindings(c.copy(codeRevision = "1" * 40)), Vector.empty)
    assertEquals(CodeIdentity.runningFindings(c.copy(coreCodeDigest = "0" * 64)).size, 1)
    assertEquals(CodeIdentity.runningFindings(c.copy(libraryDigest = "0" * 64)).size, 1)
    assertEquals(CodeIdentity.runningFindings(c.copy(moduleCodeDigest = "0" * 64)).size, 1)
    assertEquals(CodeIdentity.runningFindings(c.copy(configResourceDigest = "0" * 64)).size, 1)
    assertEquals(CodeIdentity.runningFindings(c.copy(method = "er-code-digest-v1: x")).size, 1)
    // an identity recorded before ER-5 (no core digest) is never the running code
    val old = CodeIdentity(c.codeRevision, "clean", c.moduleCodeDigest, "er-code-digest-v1: x")
    assertEquals(CodeIdentity.runningFindings(old).size, 4)
    // an er-code-digest-v2 identity (ER-5/ER-6: no configuration digest, no shadowing check) is
    // never the running code either
    val v2 = CodeIdentity(
      c.codeRevision,
      "clean",
      c.moduleCodeDigest,
      "er-code-digest-v2: module, core, libraries",
      c.coreCodeDigest,
      c.libraryDigest
    )
    assertEquals(CodeIdentity.runningFindings(v2).size, 2)
    // ER-8: an er-code-digest-v3 identity (same four digests, the v3 method) is not the running
    // code either
    val v3 = c.copy(method = "er-code-digest-v3: module, core, libraries, config resources")
    assertEquals(CodeIdentity.runningFindings(v3).size, 1)
    assert(c.method.startsWith("er-code-digest-v6:"))
    assert(CodeIdentity.RetiredMethodIds("er-code-digest-v3"))
    assert(CodeIdentity.RetiredMethodIds("er-code-digest-v4"))
    assert(CodeIdentity.RetiredMethodIds("er-code-digest-v5"))
    // ER-9 / ER-9c: v4 and v5 identities are not the running code
    assert(CodeIdentity.runningFindings(c.copy(method = "er-code-digest-v4: x")).nonEmpty)
    assert(CodeIdentity.runningFindings(c.copy(method = "er-code-digest-v5: x")).nonEmpty)
    // ER-9c: the JVM-arguments digest is recorded but never compared
    assert(c.jvmArgumentsDigest.length == 64, c.jvmArgumentsDigest)
    assertEquals(CodeIdentity.runningFindings(c.copy(jvmArgumentsDigest = "0" * 64)), Vector.empty)
  }

  // ------------------------------------------------------------------ ER-7 (H7-A1)

  private def dirWith(files: (String, Array[Byte])*): Path =
    val d = Files.createTempDirectory("er-cp")
    files.foreach { (n, b) =>
      val p = d.resolve(n)
      Files.createDirectories(p.getParent)
      Files.write(p, b)
    }
    d

  private def loader(roots: Path*): ClassLoader =
    java.net.URLClassLoader(roots.map(_.toUri.toURL).toArray, null)

  test("ER-7 H7-A1: a class available from a second classpath location fails closed") {
    val a = copyOfCore()
    val names = right(CodeIdentity.filesAt(a, "scholarchain/core/")).map(_._1)
    assertEquals(CodeIdentity.shadowingFindings(loader(a), a, names), Vector.empty, "control")
    // another Normalize$ class in a second classpath entry, before or after the hashed tree
    val n = "scholarchain/core/validation/Normalize$.class"
    val b = dirWith(n -> Array[Byte](1, 2, 3))
    Vector(loader(b, a), loader(a, b)).foreach { l =>
      val fs = CodeIdentity.shadowingFindings(l, a, names)
      assertEquals(fs.size, 1, fs)
      assert(fs.head.contains("Normalize$") && fs.head.contains("2 classpath locations"), fs)
    }
    // a hashed class that the loader resolves only outside the hashed tree
    val out = CodeIdentity.shadowingFindings(loader(b), a, Vector(n))
    assert(out.exists(_.contains("outside the hashed")), out)
    // a hashed class that the loader cannot see at all
    val gone = CodeIdentity.shadowingFindings(loader(), a, Vector(n))
    assert(gone.exists(_.contains("not visible")), gone)
    // a class only in the second entry (not a hashed name) is not a finding
    val extra = dirWith("scholarchain/core/validation/Extra.class" -> Array[Byte](9))
    assertEquals(CodeIdentity.shadowingFindings(loader(a, extra), a, names), Vector.empty)
    // jar code sources: a class inside the hashed jar is accepted
    val jar = Files.createTempFile("er-core", ".jar")
    val out2 = java.util.jar.JarOutputStream(Files.newOutputStream(jar))
    try
      out2.putNextEntry(java.util.jar.JarEntry(n))
      out2.write(Array[Byte](4, 5, 6))
      out2.closeEntry()
    finally out2.close()
    assertEquals(CodeIdentity.shadowingFindings(loader(jar), jar, Vector(n)), Vector.empty)
    assert(CodeIdentity.shadowingFindings(loader(jar, b), jar, Vector(n)).nonEmpty)
  }

  /** `CodeIdentity.analysisIdentity` (ER-8c F2: the ANALYSIS helper; the production identity only
    * accepts the forked JDK chain) of the same code loaded through a fresh exact URLClassLoader
    * over `roots` (the code runs in that loader, so its identity is computed from that classpath).
    * `method` = "current" computes the production identity instead.
    */
  private def identityVia(roots: Vector[Path], method: String = "analysisIdentity"): String =
    val l = java.net.URLClassLoader(
      roots.map(_.toUri.toURL).toArray,
      ClassLoader.getPlatformClassLoader
    )
    try
      val obj = l
        .loadClass("scholarchain.entityresolution.resolve.CodeIdentity$")
        .getField("MODULE$")
        .get(null)
      val m = obj.getClass.getMethod(method, classOf[String], classOf[String])
      m.invoke(obj, "0" * 40, "dirty").toString
    finally l.close()

  /** The classpath of the running test code: the URLs of its class loader chain, then
    * `java.class.path` (sbt may run tests in layered URL class loaders).
    */
  private lazy val testClasspath: Vector[Path] =
    def urls(l: ClassLoader): Vector[Path] = l match
      case null                       => Vector.empty
      case u: java.net.URLClassLoader =>
        u.getURLs.toVector.flatMap(x => scala.util.Try(Paths.get(x.toURI)).toOption) ++
          urls(u.getParent)
      case o => urls(o.getParent)
    val prop = System
      .getProperty("java.class.path")
      .split(java.io.File.pathSeparator)
      .toVector
      .filter(_.nonEmpty)
      .map(Paths.get(_))
    (urls(classOf[CodeIdentity].getClassLoader) ++ prop).distinct

  test("ER-7 H7-A1: a shadowed core class or another reference.conf invalidates the identity") {
    assert(testClasspath.contains(coreRoot), s"core root $coreRoot is not on java.class.path")
    val control = identityVia(testClasspath)
    assert(control.startsWith("Right("), control)
    // the same core class (identical bytes) also in an earlier classpath entry: fail closed, so
    // runs, calibration, freeze and held-out evaluation are all refused in that JVM
    val n = "scholarchain/core/blocking/ParsedName.class"
    val bytes = right(CodeIdentity.filesAt(coreRoot, "scholarchain/core/")).find(_._1 == n).get._2
    val shadowed = identityVia(dirWith(n -> bytes) +: testClasspath)
    assert(shadowed.startsWith("Left(") && shadowed.contains("class shadowing"), shadowed)
    // a module class too
    val moduleRoot = rootOf("scholarchain.entityresolution.resolve.CodeIdentity$")
    val mn = "scholarchain/entityresolution/resolve/Scorer$.class"
    val mbytes =
      right(CodeIdentity.filesAt(moduleRoot, "scholarchain/entityresolution/"))
        .find(_._1 == mn)
        .get
        ._2
    val mshadowed = identityVia(testClasspath :+ dirWith(mn -> mbytes))
    assert(mshadowed.startsWith("Left(") && mshadowed.contains("class shadowing"), mshadowed)
    // another reference.conf on the classpath: same code digests, another configuration digest,
    // so an identity recorded without it is not the running code there
    val conf =
      dirWith("reference.conf" -> "scholarchain { blocking { maxBlockSize = 9 } }\n".getBytes)
    val withConf = identityVia(conf +: testClasspath)
    assert(withConf.startsWith("Right("), withConf)
    assertNotEquals(withConf, control)
    val running = right(CodeIdentity.current("0" * 40, "dirty"))
    assert(withConf.contains(running.coreCodeDigest) && withConf.contains(running.moduleCodeDigest))
    assert(!withConf.contains(running.configResourceDigest), withConf)
  }

  test("ER-7 H7-A1: the running module and core classes are not shadowed") {
    val moduleRoot = rootOf("scholarchain.entityresolution.resolve.CodeIdentity$")
    val m = right(CodeIdentity.filesAt(moduleRoot, "scholarchain/entityresolution/")).map(_._1)
    val ml = classOf[CodeIdentity].getClassLoader
    assertEquals(CodeIdentity.shadowingFindings(ml, moduleRoot, m), Vector.empty)
    val c = right(CodeIdentity.filesAt(coreRoot, "scholarchain/core/")).map(_._1)
    val cl = Class.forName("scholarchain.core.validation.Normalize$").getClassLoader
    assertEquals(CodeIdentity.shadowingFindings(cl, coreRoot, c), Vector.empty)
    assert(CodeIdentity.current("0" * 40, "dirty").isRight)
  }

  test("ER-7 H7-A1: configuration resources (reference.conf, application.*) are bound by bytes") {
    val coreLoader = Class.forName("scholarchain.core.config.ConfigLoader$").getClassLoader
    assertEquals(
      CodeIdentity.configResourceDigest(),
      CodeIdentity.configResourcesDigestOf(coreLoader)
    )
    // core's own reference.conf (outside scholarchain/core/) is visible to that loader
    val refs = coreLoader.getResources("reference.conf")
    assert(refs.hasMoreElements, "core reference.conf not visible")
    val conf = "scholarchain {\n  configVersion = 1\n}\n".getBytes
    val d1 = dirWith("reference.conf" -> conf)
    val base = right(CodeIdentity.configResourcesDigestOf(loader(d1)))
    assertEquals(
      right(CodeIdentity.configResourcesDigestOf(loader(dirWith("reference.conf" -> conf)))),
      base
    )
    val changed = dirWith(
      "reference.conf" -> "scholarchain { configVersion = 1, blocking { maxBlockSize = 7 } }\n".getBytes
    )
    assertNotEquals(right(CodeIdentity.configResourcesDigestOf(loader(changed))), base)
    // another reference.conf earlier or later on the classpath, or an application.conf
    assertNotEquals(right(CodeIdentity.configResourcesDigestOf(loader(changed, d1))), base)
    assertNotEquals(right(CodeIdentity.configResourcesDigestOf(loader(d1, changed))), base)
    assertNotEquals(
      right(CodeIdentity.configResourcesDigestOf(loader(changed, d1))),
      right(CodeIdentity.configResourcesDigestOf(loader(d1, changed))),
      "merge order matters"
    )
    val app = dirWith("application.conf" -> "x = 1\n".getBytes)
    assertNotEquals(right(CodeIdentity.configResourcesDigestOf(loader(d1, app))), base)
    assertNotEquals(right(CodeIdentity.configResourcesDigestOf(loader())), base)
  }

  private def policyFile(name: String): Path =
    Vector(Paths.get("modules/entity-resolution/policy", name), Paths.get("policy", name))
      .find(Files.isRegularFile(_))
      .getOrElse(fail(s"policy file $name not found"))

  test("ER-7 H7-A1: the policy digest binds the EFFECTIVE configuration values, not file bytes") {
    import scholarchain.core.blocking.CandidateEntityKind.RESEARCHER
    val src = policyFile("er-resolution-v1.p0r12.researcher.conf")
    val text = new String(Files.readAllBytes(src), "UTF-8")
    def load(t: String) =
      val p = Files.createTempFile("er-eff", ".conf")
      Files.write(p, t.getBytes("UTF-8"))
      right(LoadedPolicy.load(RESEARCHER, p))
    val base = load(text)
    val digest =
      (lp: LoadedPolicy) => PolicyDescriptor.ofLoaded(Vector(lp), "none-unavailable").digest
    // a comment changes the bytes (configHash) but no decision value: same policy digest
    val commented = load(text + "\n# a comment\n")
    assertNotEquals(commented.configSha256, base.configSha256)
    assertEquals(digest(commented), digest(base))
    // a changed effective value changes the policy digest
    val other = load(text.replace("acceptThreshold = 0.95", "acceptThreshold = 0.96"))
    assertNotEquals(digest(other), digest(base))
    val block = load(text.replace("maxBlockSize = 200", "maxBlockSize = 201"))
    assertNotEquals(digest(block), digest(base))
  }

  // ------------------------------------------------------------------ ER-8 (H8-A1, v4)

  private def norm(p: Path): Path = p.toAbsolutePath.normalize

  /** The fields of a `Right(CodeIdentity(...))` string produced in another class loader: module
    * digest (3rd field) and core, library, config digests (the last three; the method text in
    * between contains commas).
    */
  private def digests(s: String): (String, String, String, String) =
    assert(s.startsWith("Right(CodeIdentity("), s)
    val fs = s.stripPrefix("Right(CodeIdentity(").stripSuffix("))").split(",").toVector
    (fs(2), fs(fs.size - 3), fs(fs.size - 2), fs(fs.size - 1))

  /** `CodeIdentity.current` computed by a copy of the module loaded through `l` (a fresh loader).
    */
  private def identityIn(l: ClassLoader): String =
    val obj = l
      .loadClass("scholarchain.entityresolution.resolve.CodeIdentity$")
      .getField("MODULE$")
      .get(null)
    val m = obj.getClass.getMethod("current", classOf[String], classOf[String])
    m.invoke(obj, "0" * 40, "dirty").toString

  private def jarOf(files: Vector[(String, Array[Byte])]): Path =
    val jar = Files.createTempFile("er8-root", ".jar")
    val out = java.util.jar.JarOutputStream(Files.newOutputStream(jar))
    try
      files.foreach { (n, b) =>
        out.putNextEntry(java.util.jar.JarEntry(n))
        out.write(b)
        out.closeEntry()
      }
    finally out.close()
    jar

  private lazy val moduleRoot = norm(rootOf("scholarchain.entityresolution.resolve.CodeIdentity$"))

  test("ER-8 H8-A1 (1): every module and core root of the forked runtime is enumerated") {
    val l = classOf[CodeIdentity].getClassLoader
    val layers = right(CodeIdentity.loaderChain(l))
    // the supported runtime: the forked JDK chain only (no sbt loader in this JVM)
    assertEquals(
      layers.map(_.loaderClass),
      Vector(CodeIdentity.AppLoaderClass, CodeIdentity.PlatformLoaderClass, "bootstrap")
    )
    // the application loader's roots are java.class.path (plus manifest Class-Path entries)
    val cp = System
      .getProperty("java.class.path")
      .split(java.io.File.pathSeparator)
      .toVector
      .map(p => norm(Paths.get(p)))
    assert(cp.forall(layers.head.roots.contains), layers.head.roots)
    assertEquals(CodeIdentity.agreementFindings(l, layers), Vector.empty)
    val (mods, cores) = right(CodeIdentity.runningRoots())
    // the module root and this suite's own test-classes root (module tests live under
    // scholarchain/entityresolution/) are both enumerated and hashed in the test runtime
    assert(mods.contains(moduleRoot), mods)
    assert(mods.contains(norm(rootOf(classOf[CodeDigestSuite].getName))), mods)
    assertEquals(cores, Vector(norm(coreRoot)))
    // cross-check against resource probes: every served tree location lies in an enumerated tree
    // root, and every enumerated directory root is served
    Vector(CodeIdentity.ModulePrefix -> mods, CodeIdentity.CorePrefix -> cores).foreach {
      (prefix, roots) =>
        val served = l.getResources(prefix).asScala.toVector
        served.foreach { u =>
          assertEquals(u.getProtocol, "file", u.toString)
          val p = norm(Paths.get(u.toURI))
          assert(roots.exists(r => p.startsWith(r)), s"$u outside $roots")
        }
        roots.filter(Files.isDirectory(_)).foreach { r =>
          assert(served.exists(u => norm(Paths.get(u.toURI)).startsWith(r)), s"$r not served")
        }
    }
    // the running digests are exactly the per-root digests of those roots
    val ord = scholarchain.core.id.CodePointOrder.ordering
    val mparts = mods.map(r => right(CodeIdentity.digestAt(r))).sorted(using ord)
    val expectedModule =
      if mparts.size == 1 then mparts.head
      else Hashing.digest("er-code-digest-v4/module-roots", mparts*)
    assertEquals(right(CodeIdentity.moduleCodeDigest()), expectedModule)
    val cparts = cores.map(r => right(CodeIdentity.coreDigestAt(r))).sorted(using ord)
    assertEquals(
      right(CodeIdentity.coreCodeDigest()),
      Hashing.digest("er-code-digest-v2/core-roots", cparts*)
    )
  }

  test("ER-8 H8-A1 (2, 3): UNIQUE module or core code in an additional root is hashed") {
    val control = digests(identityVia(testClasspath))
    val uniqueName = "scholarchain/entityresolution/resolve/ErEightUniqueExtra.class"
    assert(!Files.exists(moduleRoot.resolve(uniqueName)), "precondition: a new class name")
    val extraDir = dirWith(uniqueName -> Array[Byte](1, 2, 3))
    val withDir = digests(identityVia(testClasspath :+ extraDir))
    assertNotEquals(withDir._1, control._1, "additional module code (directory) is hashed")
    assertEquals(withDir._2, control._2, "core unchanged")
    val extraJar = jarOf(Vector(uniqueName -> Array[Byte](1, 2, 3)))
    val withJar = digests(identityVia(testClasspath :+ extraJar))
    assertNotEquals(withJar._1, control._1, "additional module code (jar) is hashed")
    // the same additional code digests equally from a directory and from a jar
    assertEquals(withJar._1, withDir._1)
    // changing the additional code changes the digest
    val changedDir = dirWith(uniqueName -> Array[Byte](1, 2, 4))
    assertNotEquals(digests(identityVia(testClasspath :+ changedDir))._1, withDir._1)
    val changedJar = jarOf(Vector(uniqueName -> Array[Byte](1, 2, 4)))
    assertNotEquals(digests(identityVia(testClasspath :+ changedJar))._1, withJar._1)
    // core too: a unique core class in another root
    val coreName = "scholarchain/core/blocking/ErEightUniqueCore.class"
    val coreExtra = digests(identityVia(dirWith(coreName -> Array[Byte](7)) +: testClasspath))
    assertNotEquals(coreExtra._2, control._2, "additional core code is hashed")
    assertEquals(coreExtra._1, control._1, "module unchanged")
    val coreChanged = digests(identityVia(dirWith(coreName -> Array[Byte](8)) +: testClasspath))
    assertNotEquals(coreChanged._2, coreExtra._2)
    // a duplicate (shadowing) module class in an additional root stays refused
    val mn = "scholarchain/entityresolution/resolve/Scorer$.class"
    val mbytes = right(CodeIdentity.filesAt(moduleRoot, "scholarchain/entityresolution/"))
      .find(_._1 == mn)
      .get
      ._2
    val shadow = identityVia(testClasspath :+ jarOf(Vector(mn -> mbytes)))
    assert(shadow.startsWith("Left(") && shadow.contains("class shadowing"), shadow)
  }

  test("ER-8 H8-A1 (7): the same code digests equally from class directories and from jars") {
    val control = digests(identityVia(testClasspath))
    val moduleJar = jarOf(right(CodeIdentity.filesAt(moduleRoot, "")))
    val coreJar = jarOf(right(CodeIdentity.filesAt(norm(coreRoot), "")))
    val asJars = testClasspath.map { p =>
      val n = norm(p)
      if n == moduleRoot then moduleJar else if n == norm(coreRoot) then coreJar else p
    }
    assert(asJars.contains(moduleJar) && asJars.contains(coreJar), "both roots replaced")
    val j = digests(identityVia(asJars))
    assertEquals(j._1, control._1, "module digest")
    assertEquals(j._2, control._2, "core digest")
    assertEquals(j._3, control._3, "library digest")
    assertEquals(j._4, control._4, "configuration resources")
  }

  test("ER-8 H8-A1 (6): an unsupported class loader or a non-file root fails closed") {
    val urls = testClasspath.map(_.toUri.toURL).toArray
    val custom = ErEightCustomLoader(urls, ClassLoader.getPlatformClassLoader)
    try
      val r = CodeIdentity.loaderChain(custom)
      assert(r.left.exists(_.contains("unknown class loader type")), r.toString)
      val s = identityIn(custom)
      assert(s.startsWith("Left(") && s.contains("unknown class loader type"), s)
    finally custom.close()
    // a nested-jar (jar:) URL as a classpath root is refused
    val jar = jarOf(Vector("x/y.txt" -> Array[Byte](1)))
    val nested = java.net.URLClassLoader(
      Array(java.net.URI(s"jar:${jar.toUri}!/x/").toURL),
      ClassLoader.getPlatformClassLoader
    )
    try
      val r = CodeIdentity.loaderChain(nested)
      assert(r.left.exists(_.contains("not a file: URL")), r.toString)
    finally nested.close()
    // a served resource outside the enumerated roots breaks the agreement
    val l = classOf[CodeIdentity].getClassLoader
    val layers = right(CodeIdentity.loaderChain(l))
    val emptied = layers.map(x => x.copy(roots = x.roots.filterNot(_ == moduleRoot)))
    assert(CodeIdentity.agreementFindings(l, emptied).exists(_.contains("not inside")))
  }

/** ER-9 (H9-A1, er-code-digest-v5): the library digest covers EVERY runtime dependency root. */
class CodeDigestV5Suite extends munit.FunSuite:
  private def norm(p: Path): Path = p.toAbsolutePath.normalize
  private def right[A](e: Either[?, A]): A = e.fold(x => fail(s"unexpected Left: $x"), a => a)

  private lazy val testClasspath: Vector[Path] = System
    .getProperty("java.class.path")
    .split(java.io.File.pathSeparator)
    .toVector
    .filter(_.nonEmpty)
    .map(p => norm(Paths.get(p)))

  private def jar(files: (String, Array[Byte])*): Path =
    val j = Files.createTempFile("er9-lib", ".jar")
    val out = java.util.jar.JarOutputStream(Files.newOutputStream(j))
    try
      files.foreach { (n, b) =>
        out.putNextEntry(java.util.jar.JarEntry(n))
        out.write(b)
        out.closeEntry()
      }
    finally out.close()
    j

  /** (module, core, library, config) digests of `analysisIdentity` in a fresh loader over roots. */
  private def digestsVia(roots: Vector[Path]): (String, String, String, String) =
    val l =
      java.net.URLClassLoader(roots.map(_.toUri.toURL).toArray, ClassLoader.getPlatformClassLoader)
    try
      val obj = l
        .loadClass("scholarchain.entityresolution.resolve.CodeIdentity$")
        .getField("MODULE$")
        .get(null)
      val s = obj.getClass
        .getMethod("analysisIdentity", classOf[String], classOf[String])
        .invoke(obj, "0" * 40, "dirty")
        .toString
      assert(s.startsWith("Right(CodeIdentity("), s)
      val fs = s.stripPrefix("Right(CodeIdentity(").stripSuffix("))").split(",").toVector
      (fs(2), fs(fs.size - 3), fs(fs.size - 2), fs(fs.size - 1))
    finally l.close()

  test("ER-9 v5: the running layout hashes every non-module, non-core root of java.class.path") {
    val layout = right(CodeIdentity.runningLayout())
    val (mods, cores) = right(CodeIdentity.runningRoots())
    val libs = layout.filter(_._1 == "library").map(x => norm(Paths.get(x._2)) -> x._3)
    val expected = testClasspath.distinct
      .filterNot(p => mods.contains(p) || cores.contains(p))
      .filter(p => Files.isRegularFile(p) || (Files.isDirectory(p) && hasFile(p)))
    // every java.class.path root that serves something and is not module or core is hashed (jar
    // manifest Class-Path entries are enumerated in addition)
    assert(expected.toSet.subsetOf(libs.map(_._1).toSet), expected.diff(libs.map(_._1)))
    assert(libs.forall((p, _) => !mods.contains(p) && !cores.contains(p)))
    libs.foreach((p, k) => assert(k.startsWith("jar:") || k.startsWith("dir:"), s"$p $k"))
    // the anchor libraries (uPickle, ujson, Typesafe Config, Scala) are among them, and so are
    // the dependencies v4 omitted (for example upickle-core and geny, when on the classpath)
    Vector("upickle.default$", "ujson.Value", "com.typesafe.config.ConfigFactory").foreach { c =>
      val r = norm(Paths.get(Class.forName(c).getProtectionDomain.getCodeSource.getLocation.toURI))
      assert(libs.exists(_._1 == r), c)
    }
    Vector("upickle.core.Types", "geny.Generator").foreach { c =>
      scala.util.Try(Class.forName(c)).toOption.foreach { k =>
        val r = norm(Paths.get(k.getProtectionDomain.getCodeSource.getLocation.toURI))
        assert(libs.exists(_._1 == r), s"$c from $r is not hashed")
      }
    }
    assert(
      CodeIdentity.current("0" * 40, "dirty").toOption.get.method.startsWith("er-code-digest-v6")
    )
  }

  private def hasFile(d: Path): Boolean =
    val s = Files.walk(d)
    try s.anyMatch(p => Files.isRegularFile(p))
    finally s.close()

  test("ER-9 v5: a previously omitted dependency jar is hashed; changed bytes change the digest") {
    val control = digestsVia(testClasspath)
    val dep = jar("geny/ErNineFake.class" -> Array[Byte](1, 2, 3))
    val withDep = digestsVia(testClasspath :+ dep)
    assertNotEquals(withDep._3, control._3, "an extra dependency root changes the library digest")
    assertEquals((withDep._1, withDep._2, withDep._4), (control._1, control._2, control._4))
    val changed = jar("geny/ErNineFake.class" -> Array[Byte](1, 2, 4))
    assertNotEquals(digestsVia(testClasspath :+ changed)._3, withDep._3)
    // relocation of identical bytes does not change it (keys are location independent)
    val moved = Files.createTempDirectory("er9-moved").resolve("relocated.jar")
    Files.copy(dep, moved)
    assertEquals(digestsVia(testClasspath :+ moved)._3, withDep._3)
    // a library DIRECTORY root is hashed by content too
    val dir = Files.createTempDirectory("er9-libdir")
    Files.createDirectories(dir.resolve("geny"))
    Files.write(dir.resolve("geny/ErNineDir.class"), Array[Byte](5))
    val withDir = digestsVia(testClasspath :+ dir)
    assertNotEquals(withDir._3, control._3)
    Files.write(dir.resolve("geny/ErNineDir.class"), Array[Byte](6))
    // (a fresh loader recomputes: the change is seen)
    assertNotEquals(digestsVia(testClasspath :+ dir)._3, withDir._3)
  }

  test("ER-9 v5: root keys are location independent; refusals stay intact") {
    val j = jar("a/B.class" -> Array[Byte](1))
    val k = right(CodeIdentity.libraryRootKey(j))
    val copy = Files.createTempDirectory("er9-copy").resolve("other-name.jar")
    Files.copy(j, copy)
    assertEquals(right(CodeIdentity.libraryRootKey(copy)), k)
    assert(k.exists(_.startsWith("jar:")))
    // an empty directory serves nothing and has no key; a missing root is skipped
    assertEquals(right(CodeIdentity.libraryRootKey(Files.createTempDirectory("er9-empty"))), None)
    // a symbolic link as a library root or inside a library directory is refused
    val link = Files.createTempDirectory("er9-link").resolve("lib.jar")
    Files.createSymbolicLink(link, j)
    assert(CodeIdentity.libraryRootKey(link).isLeft)
    val d = Files.createTempDirectory("er9-dirlink")
    Files.createSymbolicLink(d.resolve("x.class"), j)
    assert(CodeIdentity.libraryRootKey(d).isLeft)
    val s = scala.util.Try {
      val l = java.net.URLClassLoader(
        (testClasspath :+ d).map(_.toUri.toURL).toArray,
        ClassLoader.getPlatformClassLoader
      )
      try
        val obj = l
          .loadClass("scholarchain.entityresolution.resolve.CodeIdentity$")
          .getField("MODULE$")
          .get(null)
        obj.getClass
          .getMethod("analysisIdentity", classOf[String], classOf[String])
          .invoke(obj, "0" * 40, "dirty")
          .toString
      finally l.close()
    }.get
    assert(s.startsWith("Left(") && s.contains("symbolic link"), s)
    // the production identity still accepts only the forked JDK chain
    assertEquals(
      CodeIdentity.SupportedChain,
      Vector(CodeIdentity.AppLoaderClass, CodeIdentity.PlatformLoaderClass, "bootstrap")
    )
    // the JDK is not hashed: recorded for information only
    assert(CodeIdentity.jdkDescription.nonEmpty)
  }

/** ER-9c (H9-A1, er-code-digest-v6): finding 8 residuals. */
class CodeDigestV6Suite extends munit.FunSuite:
  private def norm(p: Path): Path = p.toAbsolutePath.normalize
  private def right[A](e: Either[?, A]): A = e.fold(x => fail(s"unexpected Left: $x"), a => a)
  private lazy val moduleRoot =
    norm(Paths.get(classOf[CodeIdentity].getProtectionDomain.getCodeSource.getLocation.toURI))
  private lazy val testClasspath: Vector[Path] = System
    .getProperty("java.class.path")
    .split(java.io.File.pathSeparator)
    .toVector
    .filter(_.nonEmpty)
    .map(p => norm(Paths.get(p)))

  private def write(root: Path, files: Vector[(String, Array[Byte])]): Path =
    files.foreach { (n, b) =>
      val p = root.resolve(n)
      Files.createDirectories(p.getParent)
      Files.write(p, b)
    }
    root

  private def moduleCopy(extra: (String, Array[Byte])*): Path =
    write(
      Files.createTempDirectory("er9c-mod"),
      right(CodeIdentity.filesAt(moduleRoot, "")) ++ extra
    )

  /** `analysisIdentity` in a fresh exact URLClassLoader over `roots`, as a string. */
  private def identityVia(roots: Vector[Path]): String =
    val l =
      java.net.URLClassLoader(roots.map(_.toUri.toURL).toArray, ClassLoader.getPlatformClassLoader)
    try
      val obj = l
        .loadClass("scholarchain.entityresolution.resolve.CodeIdentity$")
        .getField("MODULE$")
        .get(null)
      obj.getClass
        .getMethod("analysisIdentity", classOf[String], classOf[String])
        .invoke(obj, "0" * 40, "dirty")
        .toString
    finally l.close()

  private def fields(s: String): (String, String, String) =
    assert(s.startsWith("Right(CodeIdentity("), s)
    val fs = s.stripPrefix("Right(CodeIdentity(").stripSuffix("))").split(",").toVector
    (fs(2), fs(fs.size - 3), fs(fs.size - 2))

  private def replaceModule(root: Path) =
    testClasspath.map(p => if p == moduleRoot then root else p)

  test("ER-9c 8a: a class outside the module/core prefix in a module root is hashed") {
    val plain = fields(identityVia(replaceModule(moduleCopy())))
    val control = fields(identityVia(testClasspath))
    assertEquals(plain, control, "an exact copy of the module root digests equally")
    val rest = "evil/ErNineCRest.class"
    val withRest = fields(identityVia(replaceModule(moduleCopy(rest -> Array[Byte](1, 2)))))
    assertEquals(withRest._1, control._1, "module digest (prefix files) unchanged")
    assertNotEquals(withRest._3, control._3, "the non-prefix class is hashed (library digest)")
    val changed = fields(identityVia(replaceModule(moduleCopy(rest -> Array[Byte](1, 3)))))
    assertNotEquals(changed._3, withRest._3, "changing it changes the digest")
    // ... and shadow-checked: the same class name in another root is refused
    val other = write(Files.createTempDirectory("er9c-other"), Vector(rest -> Array[Byte](9)))
    val shadow = identityVia(replaceModule(moduleCopy(rest -> Array[Byte](1, 2))) :+ other)
    assert(shadow.startsWith("Left(") && shadow.contains("class shadowing"), shadow)
    // the running layout reports the rest keys of module / core roots separately
    val layout = right(CodeIdentity.runningLayout())
    layout.filter(_._1 == "rest").foreach(x => assert(x._3.startsWith("rest:"), x))
  }

  test("ER-9c 8b: JVM options that change code outside the classpath are refused") {
    val refused = Vector(
      "-javaagent:/x/agent.jar",
      "-agentlib:jdwp=transport=dt_socket",
      "-agentpath:/x/libagent.so",
      "--patch-module=java.base=/x",
      "-Xbootclasspath/a:/x.jar",
      "--module-path=/x",
      "-p",
      "--upgrade-module-path=/x",
      "-Djava.system.class.loader=x.Loader"
    )
    refused.foreach(a => assertEquals(CodeIdentity.jvmArgumentFindings(Vector(a)).size, 1, a))
    val harmless =
      Vector("-Xmx1g", "-XX:+ExitOnOutOfMemoryError", "-Dfoo=bar", "-Djava.io.tmpdir=/t")
    assertEquals(CodeIdentity.jvmArgumentFindings(harmless), Vector.empty)
    // the digest is recorded (informational) and deterministic
    assertEquals(
      CodeIdentity.jvmArgumentsDigestOf(harmless),
      CodeIdentity.jvmArgumentsDigestOf(harmless)
    )
    assertNotEquals(
      CodeIdentity.jvmArgumentsDigestOf(harmless),
      CodeIdentity.jvmArgumentsDigestOf(harmless :+ "-Xss2m")
    )
    // this forked JVM uses none of them; its recorded digest is that of its input arguments
    val args = java.lang.management.ManagementFactory.getRuntimeMXBean.getInputArguments
    val actual = scala.jdk.CollectionConverters.ListHasAsScala(args).asScala.toVector
    assertEquals(CodeIdentity.jvmArgumentFindings(actual), Vector.empty)
    assertEquals(
      right(CodeIdentity.current("0" * 40, "dirty")).jvmArgumentsDigest,
      CodeIdentity.jvmArgumentsDigestOf(actual)
    )
  }

/** ER-8c (code review F1, F2): symbolic links in directory roots and the production chain. */
class CodeDigestLinkSuite extends munit.FunSuite:
  private def norm(p: Path): Path = p.toAbsolutePath.normalize
  private def rootOf(c: String): Path =
    norm(Paths.get(Class.forName(c).getProtectionDomain.getCodeSource.getLocation.toURI))
  private lazy val moduleRoot = rootOf("scholarchain.entityresolution.resolve.CodeIdentity$")
  private def right[A](e: Either[?, A]): A = e.fold(x => fail(s"unexpected Left: $x"), identity)

  private def write(root: Path, files: Vector[(String, Array[Byte])]): Path =
    files.foreach { (n, b) =>
      val p = root.resolve(n)
      Files.createDirectories(p.getParent)
      Files.write(p, b)
    }
    root

  /** A copy of the running module root (every file) in a fresh directory. */
  private def moduleCopy(): Path =
    write(Files.createTempDirectory("er8c-mod"), right(CodeIdentity.filesAt(moduleRoot, "")))

  private lazy val testClasspath: Vector[Path] = System
    .getProperty("java.class.path")
    .split(java.io.File.pathSeparator)
    .toVector
    .filter(_.nonEmpty)
    .map(p => norm(Paths.get(p)))

  private def identityFrom(roots: Vector[Path], method: String = "analysisIdentity"): String =
    val l =
      java.net.URLClassLoader(roots.map(_.toUri.toURL).toArray, ClassLoader.getPlatformClassLoader)
    try
      val obj =
        l.loadClass("scholarchain.entityresolution.resolve.CodeIdentity$")
          .getField("MODULE$")
          .get(null)
      obj.getClass
        .getMethod(method, classOf[String], classOf[String])
        .invoke(obj, "0" * 40, "dirty")
        .toString
    finally l.close()

  private def withModule(root: Path): Vector[Path] =
    testClasspath.map(p => if p == moduleRoot then root else p)

  private def isLinkRefusal(s: String): Boolean =
    s.startsWith("Left(") && s.contains("symbolic link")

  test("ER-8c F1 control: a link-free copy of the module root verifies with the same digest") {
    val control = identityFrom(testClasspath)
    assert(control.startsWith("Right("), control)
    val copy = identityFrom(withModule(moduleCopy()))
    assertEquals(copy, control)
    assertEquals(CodeIdentity.directoryLinkFinding(moduleRoot, CodeIdentity.ModulePrefix), None)
  }

  test("ER-8c F1: a symlinked package directory in the main module root is refused") {
    val copy = moduleCopy()
    val pkg = copy.resolve("scholarchain/entityresolution/review")
    val elsewhere = Files.createTempDirectory("er8c-elsewhere").resolve("review")
    Files.move(pkg, elsewhere)
    Files.createSymbolicLink(pkg, elsewhere)
    // the class loader would still serve every review class through the link
    val s = identityFrom(withModule(copy))
    assert(isLinkRefusal(s), s)
    assert(
      CodeIdentity.filesAt(copy, CodeIdentity.ModulePrefix).left.exists(_.contains("symbolic"))
    )
    assert(CodeIdentity.digestAt(copy).isLeft)
    assert(CodeIdentity.directoryLinkFinding(copy, CodeIdentity.ModulePrefix).nonEmpty)
  }

  test("ER-8c F1: a symlinked prefix in an extra root (module or core) is refused") {
    Vector("scholarchain/entityresolution", "scholarchain/core", "scholarchain").foreach { prefix =>
      val target = Files.createTempDirectory("er8c-target")
      val unique = prefix.stripPrefix("scholarchain").stripPrefix("/")
      write(
        target,
        Vector(
          (if unique.isEmpty then "entityresolution/resolve/ErEightLinked.class"
           else "resolve/ErEightLinked.class") -> Array[Byte](1, 2)
        )
      )
      val extra = Files.createTempDirectory("er8c-extra")
      val link = extra.resolve(prefix)
      Files.createDirectories(link.getParent)
      Files.createSymbolicLink(link, target)
      val s = identityFrom(testClasspath :+ extra)
      assert(isLinkRefusal(s), s"$prefix: $s")
    }
  }

  test("ER-8c F1: a symlinked single class file (main root or extra root) is refused") {
    val copy = moduleCopy()
    val cls = copy.resolve("scholarchain/entityresolution/resolve/Scorer$.class")
    val real = Files.createTempFile("er8c-cls", ".class")
    Files.write(real, Files.readAllBytes(cls))
    Files.delete(cls)
    Files.createSymbolicLink(cls, real)
    val s = identityFrom(withModule(copy))
    assert(isLinkRefusal(s), s)
    val extra = Files.createTempDirectory("er8c-extra-cls")
    val target = Files.createTempFile("er8c-unique", ".class")
    Files.write(target, Array[Byte](3))
    val p = extra.resolve("scholarchain/entityresolution/resolve/ErEightLinkedClass.class")
    Files.createDirectories(p.getParent)
    Files.createSymbolicLink(p, target)
    val s2 = identityFrom(testClasspath :+ extra)
    assert(isLinkRefusal(s2), s2)
    // a symbolic link as the classpath root itself
    val rootLink = Files.createTempDirectory("er8c-rootlink").resolve("classes")
    Files.createSymbolicLink(rootLink, moduleCopy())
    val s3 = identityFrom(withModule(rootLink))
    assert(isLinkRefusal(s3), s3)
  }

  test("ER-8c F2: the production identity accepts only the forked JDK chain") {
    assertEquals(
      CodeIdentity.SupportedChain,
      Vector(CodeIdentity.AppLoaderClass, CodeIdentity.PlatformLoaderClass, "bootstrap")
    )
    // this (forked) JVM runs on the supported chain
    assert(CodeIdentity.current("0" * 40, "dirty").isRight)
    // an exact java.net.URLClassLoader layer is enumerable (analysis helper) but never the
    // production running identity
    val analysis = identityFrom(testClasspath)
    assert(analysis.startsWith("Right("), analysis)
    val production = identityFrom(testClasspath, "current")
    assert(
      production.startsWith("Left(") && production.contains("not the supported runtime chain"),
      production
    )
  }

/** A URLClassLoader SUBCLASS (ER-8 test only): an unsupported loader type, refused fail closed. */
final class ErEightCustomLoader(urls: Array[java.net.URL], parent: ClassLoader)
    extends java.net.URLClassLoader(urls, parent)
