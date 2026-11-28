# Single working bucket for the Phase 6 EMR Serverless validation (HA63).
# SSE-S3, no versioning (no aws_s3_bucket_versioning resource: versioning is never enabled),
# all four public-access blocks, BucketOwnerEnforced, TLS-only, prefix lifecycle rules.
#
# Every argument below is UNVERIFIED against the locked hashicorp/aws 6.x documentation (no
# registry access at authoring time); the human checks them before the approved init.

resource "aws_s3_bucket" "work" {
  bucket = local.bucket_name

  # HA63: never delete a non-empty bucket. scripts/cleanup.sh empties it first (human-only).
  force_destroy = false
}

resource "aws_s3_bucket_public_access_block" "work" {
  bucket = aws_s3_bucket.work.id

  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "work" {
  bucket = aws_s3_bucket.work.id

  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "work" {
  bucket = aws_s3_bucket.work.id

  rule {
    apply_server_side_encryption_by_default {
      # SSE-S3 (HA63). No KMS key, so no KMS permissions are needed anywhere.
      sse_algorithm = "AES256"
    }
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "work" {
  bucket = aws_s3_bucket.work.id

  rule {
    id     = "expire-checkpoints-3d"
    status = "Enabled"
    filter {
      prefix = local.prefix_checkpoints
    }
    expiration {
      days = 3
    }
  }

  rule {
    id     = "expire-logs-14d"
    status = "Enabled"
    filter {
      prefix = local.prefix_logs
    }
    expiration {
      days = 14
    }
  }

  rule {
    id     = "expire-outputs-14d"
    status = "Enabled"
    filter {
      prefix = local.prefix_outputs
    }
    expiration {
      days = 14
    }
  }

  rule {
    id     = "expire-artifacts-30d"
    status = "Enabled"
    filter {
      prefix = local.prefix_artifacts
    }
    expiration {
      days = 30
    }
  }

  rule {
    id     = "expire-inputs-30d"
    status = "Enabled"
    filter {
      prefix = local.prefix_inputs
    }
    expiration {
      days = 30
    }
  }

  # Whole bucket: abort incomplete multipart uploads after 1 day.
  # UNVERIFIED: that an empty `filter {}` means "whole bucket" without a provider warning in 6.x.
  rule {
    id     = "abort-incomplete-multipart-1d"
    status = "Enabled"
    filter {}
    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }

  # Lifecycle must be configured after ownership controls exist (ordering only).
  depends_on = [aws_s3_bucket_ownership_controls.work]
}

data "aws_iam_policy_document" "work_bucket" {
  statement {
    sid     = "DenyInsecureTransport"
    effect  = "Deny"
    actions = ["s3:*"]

    principals {
      type        = "*"
      identifiers = ["*"]
    }

    resources = [
      aws_s3_bucket.work.arn,
      "${aws_s3_bucket.work.arn}/*",
    ]

    condition {
      test     = "Bool"
      variable = "aws:SecureTransport"
      values   = ["false"]
    }
  }
}

resource "aws_s3_bucket_policy" "work" {
  bucket = aws_s3_bucket.work.id
  policy = data.aws_iam_policy_document.work_bucket.json

  # Apply the public-access block first so the policy is never evaluated without it.
  depends_on = [aws_s3_bucket_public_access_block.work]
}
