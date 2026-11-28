# EMR Serverless job runtime role (HA63).
# - Trusted ONLY by emr-serverless.amazonaws.com, conditioned on aws:SourceAccount (the expected
#   account) and aws:SourceArn (exactly this application's ARN).
# - One inline least-privilege S3 policy on exact prefixes of the work bucket.
# - NO Glue, CloudWatch or KMS permissions (in-memory catalog, S3 monitoring only, SSE-S3).
# This is a security-relevant resource: code-reviewer review and human approval of the plan.

data "aws_iam_policy_document" "runtime_trust" {
  statement {
    sid     = "EmrServerlessAssumeRole"
    effect  = "Allow"
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["emr-serverless.amazonaws.com"]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [var.expected_account_id]
    }

    condition {
      test     = "ArnEquals"
      variable = "aws:SourceArn"
      values   = [aws_emrserverless_application.spark.arn]
    }
  }
}

resource "aws_iam_role" "runtime" {
  name                 = local.runtime_role
  description          = "ScholarChain ${var.environment} EMR Serverless job runtime role (S3 exact prefixes only)"
  assume_role_policy   = data.aws_iam_policy_document.runtime_trust.json
  max_session_duration = 3600
}

data "aws_iam_policy_document" "runtime_s3" {
  # Read-only: the packaged jar and the uploaded run inputs.
  statement {
    sid     = "ReadArtifactsAndInputs"
    effect  = "Allow"
    actions = ["s3:GetObject"]
    resources = [
      "${aws_s3_bucket.work.arn}/${local.prefix_artifacts}*",
      "${aws_s3_bucket.work.arn}/${local.prefix_inputs}*",
    ]
  }

  # Read/write/delete (Spark commit protocol and checkpoints) plus multipart upload handling.
  # s3:PutObject also authorises CreateMultipartUpload/UploadPart/CompleteMultipartUpload.
  statement {
    sid    = "ReadWriteOutputsAndCheckpoints"
    effect = "Allow"
    actions = [
      "s3:GetObject",
      "s3:PutObject",
      "s3:DeleteObject",
      "s3:AbortMultipartUpload",
      "s3:ListMultipartUploadParts",
    ]
    resources = [
      "${aws_s3_bucket.work.arn}/${local.prefix_outputs}*",
      "${aws_s3_bucket.work.arn}/${local.prefix_checkpoints}*",
    ]
  }

  # Write-only: EMR Serverless S3 log delivery (monitoringConfiguration logUri s3://<bucket>/logs/).
  statement {
    sid       = "WriteLogs"
    effect    = "Allow"
    actions   = ["s3:PutObject"]
    resources = ["${aws_s3_bucket.work.arn}/${local.prefix_logs}*"]
  }

  # DELIBERATE (code-reviewer M1; security change for human approval): s3:ListBucket on the bucket
  # ARN WITHOUT an s3:prefix condition. Without ListBucket, S3 answers a HEAD/GET of a MISSING key
  # with 403 instead of 404, and the job relies on existence checks (checkpoint directory, DBLP
  # route probe, `--out` must-not-exist check, Hadoop directory probes). Hadoop/EMRFS also lists
  # with prefixes the code does not control (e.g. a parent "outputs" listing). The bucket is
  # single-purpose and holds only this stack's data, so listing key names exposes nothing else.
  # Object READ/WRITE actions stay prefix-scoped above.
  statement {
    sid       = "ListWorkBucket"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.work.arn]
  }

  # Hadoop/EMRFS may HEAD the parent "directory" keys without a trailing slash (e.g. "outputs" or
  # "checkpoints" while resolving outputs/<run> or checkpoints/<run>). Those keys never exist;
  # with GetObject on exactly these four keys (plus ListBucket) S3 returns 404 instead of 403.
  # UNVERIFIED whether EMRFS on emr-spark-8.1.0 performs such probes; this grant is read-only,
  # covers four exact never-written keys, and is the narrowest form that keeps 404 semantics.
  statement {
    sid     = "HeadParentKeys"
    effect  = "Allow"
    actions = ["s3:GetObject"]
    resources = [
      "${aws_s3_bucket.work.arn}/artifacts",
      "${aws_s3_bucket.work.arn}/inputs",
      "${aws_s3_bucket.work.arn}/outputs",
      "${aws_s3_bucket.work.arn}/checkpoints",
    ]
  }
}

resource "aws_iam_role_policy" "runtime_s3" {
  name   = "${local.runtime_role}-s3"
  role   = aws_iam_role.runtime.id
  policy = data.aws_iam_policy_document.runtime_s3.json
}
