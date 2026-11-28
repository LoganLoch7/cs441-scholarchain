package scholarchain.entityresolution.testengineer

import java.nio.file.Path

import scholarchain.entityresolution.io.MetadataPool
import scholarchain.entityresolution.review.ReviewInputs

// test-engineer bridge (tests only, no production code): exposes the module-private seam
// ReviewInputs.loadWith (HA18) to the independent suites in scholarchain.entityresolutiontests, so
// they can inspect which strings one load pooled. It adds no behaviour of its own.
object PoolSeam:
  def loadWith(roots: Vector[Path], pool: MetadataPool): Either[Vector[String], ReviewInputs] =
    ReviewInputs.loadWith(roots, pool)
