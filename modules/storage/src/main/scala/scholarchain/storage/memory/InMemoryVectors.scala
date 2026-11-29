package scholarchain.storage.memory

import scala.collection.mutable

import scholarchain.core.enums.VectorIndexKind
import scholarchain.core.id.RunId
import scholarchain.core.port.{
  EmbeddingSpec,
  PortError,
  Retrieved,
  VectorFilter,
  VectorHit,
  VectorKey,
  VectorPutResult,
  VectorRecord,
  VectorStore,
  VectorWriter
}
import scholarchain.storage.aws.Ticker
import scholarchain.storage.vectors.VectorPlanning

/** In-memory [[VectorStore]] and [[VectorWriter]] (dry runs and tests). It applies the same
  * [[VectorPlanning]] rules as the S3 Vectors adapter (client validation, core
  * `VectorWriter.decide`, query checks, hit order), the same core batch checks, and never
  * overwrites a stored vector. Its put IS atomic (one lock), unlike the live read-then-write.
  * Thread-safe.
  */
final class InMemoryVectors(
    specs: Map[VectorIndexKind, EmbeddingSpec],
    vectorLimit: Int,
    servingRunId: RunId,
    ticker: Ticker
) extends VectorStore
    with VectorWriter:
  require(VectorIndexKind.values.forall(specs.contains), "a spec is required for every index")

  private val stored = mutable.Map.empty[(VectorIndexKind, VectorKey), VectorRecord]

  def indexSpec(index: VectorIndexKind): EmbeddingSpec = specs(index)

  def query(
      index: VectorIndexKind,
      vector: Vector[Float],
      topK: Int,
      filter: Option[VectorFilter]
  ): Either[PortError, Retrieved[VectorHit]] =
    val started = ticker.nanos()
    val spec = specs(index)
    VectorPlanning.checkQuery(spec, vector, topK, vectorLimit, filter).map { _ =>
      val candidates = synchronized(stored.collect { case ((i, _), r) if i == index => r }.toVector)
      val hits = candidates
        .filter(r => filter.forall(VectorPlanning.matches(_, r.metadata)))
        .map { r =>
          VectorHit(
            r.key,
            VectorPlanning.distance(spec.distance, vector, r.values),
            r.metadata,
            index
          )
        }
        .sorted(using VectorPlanning.hitOrdering)
      Retrieved(
        hits.take(topK),
        VectorPlanning.QueryTemplateId,
        servingRunId,
        truncated = false,
        Ticker.elapsedMs(started, ticker.nanos())
      )
    }

  def get(
      index: VectorIndexKind,
      keys: Vector[VectorKey]
  ): Either[PortError, Vector[VectorRecord]] =
    VectorStore.checkGet(keys).map(ks => synchronized(ks.flatMap(k => stored.get((index, k)))))

  def put(
      index: VectorIndexKind,
      records: Vector[VectorRecord]
  ): Either[PortError, VectorPutResult] =
    VectorWriter.checkBatch(records).map { batch =>
      val (valid, invalid) = VectorPlanning.validate(specs(index), batch)
      synchronized {
        val existing =
          valid.flatMap(r => stored.get((index, r.key)).map(s => r.key -> s.metadata)).toMap
        val plan = VectorPlanning.decide(valid, existing)
        plan.toWrite.foreach(r => stored((index, r.key)) = r)
        VectorPutResult(
          plan.toWrite.size,
          plan.skippedUnchanged,
          VectorPlanning.inInputOrder(batch, invalid ++ plan.rejected)
        )
      }
    }

  def count(index: VectorIndexKind): Int = synchronized(stored.keys.count(_._1 == index))
