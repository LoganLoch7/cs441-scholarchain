# Tier 3: one S3 Vectors bucket and the five Phase 7 indexes.
#
# Resource and argument names (aws_s3vectors_vector_bucket: vector_bucket_name, force_destroy,
# encryption_configuration.sse_type; aws_s3vectors_index: index_name, vector_bucket_name,
# data_type, dimension, distance_metric, metadata_configuration.non_filterable_metadata_keys)
# are accepted by hashicorp/aws 6.74.0 (`terraform validate`, 2026-11-28).
#
# Service facts (orchestrator fact sheet aws-docs-facts-20261128.md, section 4; an unreviewed
# record of the official pages): dimension 1-4096, float32 only, cosine | euclidean, at most 10
# non-filterable keys, index name 3-63 characters; name, dimension, distance metric and
# non-filterable keys are IMMUTABLE. Changing any of them here REPLACES the index and deletes its
# vectors.
#
# Index mode: per the same fact sheet, vector buckets created on or after 2026-09-30 default to
# index mode ENHANCED, an index inherits its bucket's default, and CreateIndex has no mode field.
# This stack sets no mode: the indexes get whatever the bucket default is. The storage adapter is
# designed for the stricter CLASSIC limits, so either mode works. Whether the provider exposes a
# mode setting is recorded in README.md ("UNVERIFIED").
#
# Still UNVERIFIED: whether these resources accept tags (provider default_tags), and the
# provider's force_destroy behaviour.
#
# No embedding model is assumed: dimension and metric are variables that must equal the storage
# configuration; the non-filterable keys default to the four of the final storage design.
#
# S3 Vectors has no public-access setting: access is IAM-only (no anonymous or cross-account
# grant is created here).

resource "aws_s3vectors_vector_bucket" "vectors" {
  count = var.enable_s3_vectors ? 1 : 0

  vector_bucket_name = local.vector_bucket_name

  # Default: never delete a vector bucket that still has indexes / vectors.
  force_destroy = var.allow_destroy

  encryption_configuration {
    sse_type = "AES256"
  }
}

resource "aws_s3vectors_index" "index" {
  for_each = { for name, i in local.vector_indexes : name => i if var.enable_s3_vectors }

  vector_bucket_name = aws_s3vectors_vector_bucket.vectors[0].vector_bucket_name
  index_name         = each.key
  data_type          = var.vector_data_type
  dimension          = each.value.dimension
  distance_metric    = each.value.distance_metric

  # Omitted when no key is declared (an empty key list is not assumed to be accepted).
  dynamic "metadata_configuration" {
    for_each = length(each.value.non_filterable) > 0 ? [each.value.non_filterable] : []
    content {
      non_filterable_metadata_keys = metadata_configuration.value
    }
  }
}
