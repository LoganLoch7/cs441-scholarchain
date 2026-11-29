# Tier 1: one dedicated, versioned, general-purpose data bucket for the Phase 7 storage tests.
#
# Why a dedicated bucket and not a test prefix in the accepted Phase 6 EMR bucket:
#   - the accepted bucket has NO versioning and prefix lifecycle EXPIRY rules (its logs/ prefix,
#     which Phase 7 also uses, expires after 14 days); Phase 7 needs versioning;
#   - the accepted root module is frozen, and reuse would need changes to it (versioning,
#     lifecycle, its environment validation) and would mix test objects into Phase 6 evidence;
#   - a separate bucket in a separate state can be emptied and destroyed without touching Phase 6.
#
# Encryption: SSE-S3 (AES256), as in the accepted root. No customer-managed KMS key, so no
# principal needs kms:* permissions and no key policy has to be reviewed (a customer key would add
# a monthly charge; README.md, "Open decisions").
#
# Argument names follow the accepted root (infra/terraform/s3.tf) and the provisional runtime
# stack; they are UNVERIFIED against the locked provider documentation until the human's init.

resource "aws_s3_bucket" "data" {
  bucket = local.bucket_name

  # Default: never delete a non-empty bucket. With allow_destroy = true (teardown step 1) the
  # destroy also deletes every object VERSION and delete marker.
  force_destroy = var.allow_destroy
}

resource "aws_s3_bucket_public_access_block" "data" {
  bucket = aws_s3_bucket.data.id

  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "data" {
  bucket = aws_s3_bucket.data.id

  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_versioning" "data" {
  bucket = aws_s3_bucket.data.id

  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "data" {
  bucket = aws_s3_bucket.data.id

  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

# Lifecycle: NO expiry of current object versions (test evidence must not disappear silently).
# Only housekeeping: noncurrent versions, orphaned delete markers, incomplete multipart uploads.
resource "aws_s3_bucket_lifecycle_configuration" "data" {
  bucket = aws_s3_bucket.data.id

  rule {
    id     = "expire-noncurrent-versions"
    status = "Enabled"
    filter {}

    noncurrent_version_expiration {
      noncurrent_days = var.noncurrent_version_expiration_days
    }

    expiration {
      expired_object_delete_marker = true
    }
  }

  # UNVERIFIED (as in the accepted root): that an empty `filter {}` means "whole bucket".
  rule {
    id     = "abort-incomplete-multipart-1d"
    status = "Enabled"
    filter {}

    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }

  # Noncurrent-version rules need versioning; ordering only.
  depends_on = [aws_s3_bucket_versioning.data, aws_s3_bucket_ownership_controls.data]
}

locals {
  # TLS-only: deny every S3 action on the bucket and its objects over plain HTTP.
  bucket_policy_statements = [
    {
      Sid       = "DenyInsecureTransport"
      Effect    = "Deny"
      Principal = "*"
      Action    = "s3:*"
      Resource  = [local.bucket_arn, "${local.bucket_arn}/*"]
      Condition = {
        Bool = { "aws:SecureTransport" = "false" }
      }
    },
  ]
}

resource "aws_s3_bucket_policy" "data" {
  bucket = aws_s3_bucket.data.id
  policy = jsonencode({ Version = "2012-10-17", Statement = local.bucket_policy_statements })

  # Apply the public-access block first so the policy is never evaluated without it.
  depends_on = [aws_s3_bucket_public_access_block.data]
}
