locals {
  # Names are derived from the environment (and, for the S3 bucket, the account and region),
  # never hard-coded per account.
  #   bucket:        scholarchain-<environment>-<account>-<region>   (51 characters, < 63)
  #   vector bucket: scholarchain-<environment>-vectors
  #   tables:        scholarchain-<environment>-<name_suffix>
  name_prefix        = "scholarchain-${var.environment}"
  bucket_name        = "${local.name_prefix}-${var.expected_account_id}-${var.region}"
  vector_bucket_name = "${local.name_prefix}-vectors"

  # Deterministic ARNs of this stack's own resources. Used by the IAM policy locals so that the
  # policy text is known at plan time and can be asserted by the offline tests.
  bucket_arn        = "arn:aws:s3:::${local.bucket_name}"
  vector_bucket_arn = "arn:aws:s3vectors:${var.region}:${var.expected_account_id}:bucket/${local.vector_bucket_name}"

  # Exact S3 prefixes (Phase 7). Each ends in "/" so a key match never crosses into a sibling.
  # S3 has no prefix resource: the prefixes exist as IAM scoping only, and no marker object is
  # created.
  s3_prefixes = {
    raw              = "raw/"
    curated          = "curated/"
    graph            = "graph/"
    semantic_context = "semantic-context/"
    reports          = "reports/"
    logs             = "logs/"
  }

  # Final storage key shape: <area prefix>runs/<runId>/<relative path>. IAM object and listing
  # scopes therefore end in "<area prefix>runs/": nothing outside a run directory is granted.
  s3_run_segment = "runs/"

  # The five S3 Vectors index names (fixed by Phase 7; not a variable).
  vector_index_names = [
    "researcher-profile-v1",
    "collaboration-community-v1",
    "paper-abstract-v1",
    "collaboration-path-v1",
    "topic-institution-summary-v1",
  ]

  # Effective settings per index: the stack-wide variables, overridden per index if requested.
  vector_indexes = {
    for name in local.vector_index_names : name => {
      dimension       = try(var.vector_index_overrides[name].dimension, null) != null ? var.vector_index_overrides[name].dimension : var.vector_dimension
      distance_metric = try(var.vector_index_overrides[name].distance_metric, null) != null ? var.vector_index_overrides[name].distance_metric : var.vector_distance_metric
      non_filterable  = try(var.vector_index_overrides[name].non_filterable_metadata_keys, null) != null ? var.vector_index_overrides[name].non_filterable_metadata_keys : var.vector_non_filterable_metadata_keys
    }
  }
  vector_index_arns = [for name in local.vector_index_names : "${local.vector_bucket_arn}/index/${name}"]

  # DynamoDB: table name, the key attributes that must be declared (table keys plus GSI keys), and
  # their types (S unless attribute_types says otherwise).
  dynamodb_tables = {
    for key, t in var.dynamodb_tables : key => {
      name          = "${local.name_prefix}-${t.name_suffix}"
      arn           = "arn:aws:dynamodb:${var.region}:${var.expected_account_id}:table/${local.name_prefix}-${t.name_suffix}"
      hash_key      = t.hash_key
      range_key     = t.range_key
      ttl_attribute = t.ttl_attribute
      gsis          = t.global_secondary_indexes
      key_attributes = {
        for a in distinct(compact(concat(
          [t.hash_key, t.range_key],
          flatten([for g in t.global_secondary_indexes : [g.hash_key, g.range_key]]),
        ))) : a => lookup(t.attribute_types, a, "S")
      }
    }
  }
  dynamodb_table_arns = [for key in sort(keys(local.dynamodb_tables)) : local.dynamodb_tables[key].arn]
  # Exactly the declared GSIs (final design: only runLedger/index/bySucceededContent); no
  # index/* wildcard.
  dynamodb_index_arns = flatten([
    for key in sort(keys(local.dynamodb_tables)) : [
      for g in local.dynamodb_tables[key].gsis : "${local.dynamodb_tables[key].arn}/index/${g.name}"
    ]
  ])

  # Tables whose TTL is on (logical name => TTL attribute).
  dynamodb_ttl_attributes = {
    for key, t in local.dynamodb_tables : key => t.ttl_attribute if t.ttl_attribute != null
  }

  neptune_port = 8182

  common_tags = {
    Project     = "ScholarChain"
    Environment = var.environment
    Phase       = "7"
    Stack       = "storage"
    ManagedBy   = "terraform"
    Lifetime    = "bounded-test"
    CostBudget  = "ScholarChain-Project-25"
  }
}
