package scholarchain.hadoop.jobs

import scala.util.Try

import scholarchain.core.blocking.{CandidateSignature, MatchCandidate}
import scholarchain.core.json.Wire
import scholarchain.core.model.{DblpWorkMetadata, SourcePerson, SourceWork, WorkRecord}
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{FindingCode, ValidationFinding}

/** One decoded line of a curated core dataset, dispatched on its `schemaVersion` (derived jobs read
  * several datasets through one TextInputFormat).
  */
enum CuratedRecord:
  case Work(value: WorkRecord)
  case Metadata(value: DblpWorkMetadata)
  case Source(value: SourceWork)
  case Person(value: SourcePerson)
  case Signature(value: CandidateSignature)
  case Candidate(value: MatchCandidate)

object Curated:
  def decode(line: String): Either[Vector[ValidationFinding], CuratedRecord] =
    val version = Try(ujson.read(line)("schemaVersion").str).toOption
    version match
      case Some(v) if v == SchemaVersion.Work.value =>
        Wire.decode[WorkRecord](line).map(CuratedRecord.Work(_))
      case Some(v) if v == SchemaVersion.DblpWorkMetadata.value =>
        Wire.decode[DblpWorkMetadata](line).map(CuratedRecord.Metadata(_))
      case Some(v) if v == SchemaVersion.SourceWork.value =>
        Wire.decode[SourceWork](line).map(CuratedRecord.Source(_))
      case Some(v) if v == SchemaVersion.SourcePerson.value =>
        Wire.decode[SourcePerson](line).map(CuratedRecord.Person(_))
      case Some(v) if v == SchemaVersion.CandidateSignature.value =>
        Wire.decode[CandidateSignature](line).map(CuratedRecord.Signature(_))
      case Some(v) if v == SchemaVersion.MatchCandidate.value =>
        Wire.decode[MatchCandidate](line).map(CuratedRecord.Candidate(_))
      case other =>
        Left(
          Vector(
            ValidationFinding.of(
              FindingCode.UNSUPPORTED_SCHEMA_VERSION,
              "schemaVersion",
              s"'${other.getOrElse("missing")}' is not an input of this job"
            )
          )
        )
