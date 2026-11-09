package scholarchain.hadoop.pipeline

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.TestSupport.cp

/** GENERATED, explicitly labelled synthetic DBLP XML (UTF-8), written at test time into a fresh
  * temporary directory below java.io.tmpdir (module target). Never committed; never deleted.
  */
object Generated:
  val Label = "<!-- GENERATED SYNTHETIC fixture (scholarchain hadoop tests); not dblp data. -->"

  private def document(records: Seq[String]): String =
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + Label + "\n<dblp>\n" + records.mkString("\n") +
      "\n</dblp>\n"

  /** One article per team size, keys `journals/gen/T<i>`, author names with non-ASCII text. */
  def teamsXml(sizes: Seq[Int]): String =
    val records = sizes.zipWithIndex.map { (n, i) =>
      val authors = (1 to n).map(a => s"<author>Au$a Gen" + cp(0x4e2d) + s"$i</author>").mkString
      val title = s"Team of $n " + cp(0xe9)
      s"""<article key="journals/gen/T$i"><title>$title</title><year>2020</year>""" + authors +
        "</article>"
    }
    document(records)

  /** Articles `journals/gen/B<i>` with the given author lists and distinct titles (topic<i>). */
  def authorsXml(teams: Seq[Seq[String]]): String =
    val records = teams.zipWithIndex.map { (names, i) =>
      val authors = names.map(n => s"<author>$n</author>").mkString
      val title = s"Topic$i Sigma$i Omega$i study."
      s"""<article key="journals/gen/B$i"><title>$title</title><year>2020</year>""" + authors +
        "</article>"
    }
    document(records)

  /** Writes `content` (UTF-8) as `name` in a new temporary directory; returns (root, file). */
  def write(prefix: String, name: String, content: String): (Path, Path) =
    val root = TestSupport.tempDir(prefix)
    val file = root.resolve(name)
    Files.write(file, content.getBytes(UTF_8))
    (root, file)
