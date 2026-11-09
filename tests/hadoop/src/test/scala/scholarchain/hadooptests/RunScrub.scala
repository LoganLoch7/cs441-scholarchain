package scholarchain.hadooptests

import scholarchain.core.id.RunId

// Independent run-field normalisation for determinism checks (test-engineer's own code, not
// pipeline.LogicalOutput). ONLY these explicit run-specific fields are replaced:
//   1. `provenance.runId` at any depth, which must equal the execution's run ID;
//   2. a top-level `runId` (hadoop reject / skip / oversize formats), same rule;
//   3. each element of `provenance.inputRunIds`, through the documented correspondence map
//      `upstream` (upstream run ID of this execution -> shared token); an unmapped ID fails.
// Everything else, including every external and source lineage ID, is kept byte for byte.
object RunScrub:
  val Token = "<run>"

  def line(s: String, run: RunId, upstream: Map[String, String]): String =
    ujson.write(value(ujson.read(s), run.value, upstream, top = true))

  private def value(
      v: ujson.Value,
      run: String,
      up: Map[String, String],
      top: Boolean
  ): ujson.Value =
    if v.objOpt.isDefined then obj(v, run, up, top)
    else if v.arrOpt.isDefined then ujson.Arr.from(v.arr.map(x => value(x, run, up, top = false)))
    else v

  private def obj(
      v: ujson.Value,
      run: String,
      up: Map[String, String],
      top: Boolean
  ): ujson.Value =
    val out = ujson.Obj()
    v.obj.foreach { (k, x) =>
      val nx =
        if k == "provenance" then provenance(x, run, up)
        else if top && k == "runId" then token(x, run)
        else value(x, run, up, top = false)
      out(k) = nx
    }
    out

  private def provenance(p: ujson.Value, run: String, up: Map[String, String]): ujson.Value =
    val out = ujson.Obj()
    p.obj.foreach { (k, x) =>
      val nx =
        if k == "runId" then token(x, run)
        else if k == "inputRunIds" then ujson.Arr.from(x.arr.map(id => upstream(id.str, up)))
        else value(x, run, up, top = false)
      out(k) = nx
    }
    out

  private def token(x: ujson.Value, run: String): ujson.Value =
    if x.str == run then ujson.Str(Token)
    else throw AssertionError(s"run ID ${x.str} is not the execution's run ID $run")

  private def upstream(id: String, up: Map[String, String]): ujson.Value =
    ujson.Str(up.getOrElse(id, throw AssertionError(s"input run ID $id has no correspondence")))
