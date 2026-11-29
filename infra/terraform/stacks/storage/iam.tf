# IAM for the Phase 7 storage tests (security-relevant: code-reviewer review and human approval
# of the plan).
#
# Customer-managed POLICIES. No IAM user and no access key, ever. By default no principal role
# either; the two optional TEST roles (default OFF) are in test_roles.tf and carry exactly the
# loader / runtime-read policies below.
#
#   <prefix>-loader               loader / integration-test principal. EXACTLY the actions the
#                                 storage adapters call (final design 2026-11-28):
#                                   S3          PutObject, GetObject (also HEAD), ListBucket
#                                   DynamoDB    PutItem, GetItem, Query (six tables + the
#                                               runLedger index bySucceededContent)
#                                   S3 Vectors  PutVectors, GetVectors, QueryVectors, GetIndex
#                                   Neptune     ReadDataViaQuery (/openCypher), StartLoaderJob
#                                               (POST /loader), GetLoaderJobStatus
#                                               (GET /loader/<id>)
#                                 No delete action in any store. Graph data is written ONLY by the
#                                 bulk loader (no WriteDataViaQuery).
#   <prefix>-runtime-read         READ-ONLY runtime principal ("runtime services read-only graph
#                                 credentials"); a strict subset of the loader policy:
#                                   S3 GetObject, ListBucket; DynamoDB GetItem, Query;
#                                   S3 Vectors GetVectors, QueryVectors, GetIndex;
#                                   Neptune ReadDataViaQuery.
#   <prefix>-runtime-state-write  (tier 2 only; attached to NOTHING by default) PutItem on
#                                 querySessions and entityLinkCache, the two runtime-WRITTEN
#                                 tables. A later runtime needs it next to runtime-read; attaching
#                                 it is a separate, later human decision.
#
# Each policy contains statements only for the tiers that are enabled.
#
# S3 scope: object keys are <area prefix>runs/<runId>/<relative path>, so object ARNs and listing
# prefixes end in "<area prefix>runs/*".
#
# The statements are plain locals (not aws_iam_policy_document data sources) so that the offline
# tests can assert on the exact action lists with a mocked provider.
#
# s3:ListBucket is PREFIX-STRICT in BOTH policies (decision of the Phase 7 completion round,
# 2026-11-28: keep least privilege; the `StringLikeIfExists` fallback is NOT used and is no
# longer a planned fallback). The condition is plain `StringLike` on `s3:prefix`, with one pattern
# "<area prefix>runs/*" per granted area:
#   - A listing passes only if its `prefix` request parameter matches one of those patterns, i.e.
#     it starts with a granted "<area prefix>runs/". A listing with no prefix, an empty prefix,
#     "<area prefix>" alone or "<area prefix>runs" (no slash) is DENIED: the key is absent from
#     the request, or the value does not match, and plain StringLike then fails. No principal can
#     enumerate key names outside its run-scoped prefixes.
#   - Every area whose objects a policy may GET has the SAME pattern in its listing condition:
#     the object ARNs are "<bucket arn>/<pattern>" and both lists are built from one prefix list
#     (all_prefix_* for the loader, read_prefix_* for runtime-read). The offline tests assert
#     this one-to-one correspondence, so no readable area can be left without its listing grant.
#
# Missing objects (how "absent" is decided under this policy):
#   - Expected, UNVERIFIED service behaviour: a GET/HEAD of a key that does not exist answers 404
#     only to a caller that may list the bucket for that request; a GET/HEAD carries no
#     `s3:prefix`, so for these principals the answer is expected to be 403, the same as a real
#     denial. A 403 on GET/HEAD is therefore AMBIGUOUS.
#   - The storage adapter (storage-engineer's change of this round) disambiguates it with ONE
#     ListObjectsV2 whose `prefix` is the EXACT object key. The object is treated as absent only
#     if that listing SUCCEEDS and does not contain the key; if the listing is denied, or returns
#     the key, the 403 stays an access error.
#   - That probe is allowed exactly where the read was allowed: a full key is
#     "<area prefix>runs/<runId>/<relative path>", which matches "<area prefix>runs/*". For a key
#     outside the principal's areas (for example raw/ or logs/ for runtime-read) the probe is
#     denied too, so the adapter reports an access error and learns nothing about that key.
#   - No other condition key is used. `s3:delimiter` and `s3:max-keys` are deliberately NOT
#     constrained: they shape the response within an already-allowed prefix and cannot widen it
#     (a listing can never return a key that does not start with its `prefix`). The probe should
#     send max-keys=1 or 2 and no delimiter; the adapter must compare the returned key for
#     EQUALITY, because a prefix listing also returns longer keys ("a.json" lists "a.json.bak").
#   - Encoding: `s3:prefix` is compared with the decoded `prefix` parameter. The storage key
#     grammar is [A-Za-z0-9/._-]+, so a key holds no "*" or "?" and nothing that needs
#     percent-encoding; `encoding-type` only changes how the RESPONSE is encoded and is not part
#     of the authorization decision. ASSUMPTION (not read from documentation in this round): that
#     there is no IAM condition key for encoding-type; nothing here depends on it.
#   - Versioning: ListObjectsV2 lists current versions only, so a key whose current version is a
#     delete marker is "absent" for the probe, as it is for GET (404). s3:ListBucketVersions is
#     not granted.
#   - The core port still allows an empty listing prefix; this policy denies it by design.
#
# Documented per the orchestrator's fact sheet of 2026-11-28 (aws-docs-facts-20261128.md, an
# unreviewed record; not re-read by infra-engineer): the neptune-db action names used here and the
# condition key neptune-db:QueryLanguage (section 2); the s3vectors IAM prefix, and that
# QueryVectors with a filter or returnMetadata also needs s3vectors:GetVectors (section 4).
# Still UNVERIFIED: the VALUE "OpenCypher" of neptune-db:QueryLanguage, the neptune-db resource
# ARN form, the s3vectors index ARN form, and the exact s3vectors:GetIndex action name.

locals {
  neptune_data_arn = var.enable_neptune ? "arn:aws:neptune-db:${var.region}:${var.expected_account_id}:${aws_neptune_cluster.graph[0].cluster_resource_id}/*" : null

  all_prefix_object_arns  = [for p in values(local.s3_prefixes) : "${local.bucket_arn}/${p}${local.s3_run_segment}*"]
  all_prefix_patterns     = [for p in values(local.s3_prefixes) : "${p}${local.s3_run_segment}*"]
  read_prefix_object_arns = [for p in sort(tolist(var.runtime_read_prefixes)) : "${local.bucket_arn}/${p}${local.s3_run_segment}*"]
  read_prefix_patterns    = [for p in sort(tolist(var.runtime_read_prefixes)) : "${p}${local.s3_run_segment}*"]

  # The two runtime-written tables (final design).
  runtime_written_table_arns = [for key in ["entityLinkCache", "querySessions"] : local.dynamodb_tables[key].arn]

  # ------------------------------------------------------------ loader / integration test

  loader_statements = concat(
    # Tier 1: S3. Create and read under the six run-scoped prefixes. No delete.
    [
      {
        Sid      = "DataObjectsReadWrite"
        Effect   = "Allow"
        Action   = ["s3:GetObject", "s3:PutObject"]
        Resource = local.all_prefix_object_arns
      },
      {
        Sid       = "DataBucketList"
        Effect    = "Allow"
        Action    = ["s3:ListBucket"]
        Resource  = [local.bucket_arn]
        Condition = { StringLike = { "s3:prefix" = local.all_prefix_patterns } }
      },
    ],
    # Tier 2: DynamoDB. Conditional PutItem, GetItem and Query on the six tables and the declared
    # GSI. No batch write, no update, no delete, no scan, no table management.
    [
      for s in [
        {
          Sid      = "StateTablesReadWrite"
          Effect   = "Allow"
          Action   = ["dynamodb:GetItem", "dynamodb:Query", "dynamodb:PutItem"]
          Resource = concat(local.dynamodb_table_arns, local.dynamodb_index_arns)
        },
      ] : s if var.enable_dynamodb
    ],
    # Tier 3: S3 Vectors on the five indexes. No delete, no list.
    [
      for s in [
        {
          Sid      = "VectorIndexesReadWrite"
          Effect   = "Allow"
          Action   = ["s3vectors:PutVectors", "s3vectors:GetVectors", "s3vectors:QueryVectors", "s3vectors:GetIndex"]
          Resource = local.vector_index_arns
        },
      ] : s if var.enable_s3_vectors
    ],
    # Tier 4: Neptune data plane. Graph data is written by the bulk loader only; the loader
    # principal reads back with openCypher to verify a load. The adapters call only POST /loader,
    # GET /loader/<id> and /openCypher: no ListLoaderJobs, no GetQueryStatus (code-reviewer B1).
    [
      for s in [
        {
          Sid       = "GraphOpenCypherRead"
          Effect    = "Allow"
          Action    = ["neptune-db:ReadDataViaQuery"]
          Resource  = [local.neptune_data_arn]
          Condition = { StringEquals = { "neptune-db:QueryLanguage" = "OpenCypher" } }
        },
        {
          Sid      = "GraphBulkLoader"
          Effect   = "Allow"
          Action   = ["neptune-db:StartLoaderJob", "neptune-db:GetLoaderJobStatus"]
          Resource = [local.neptune_data_arn]
        },
      ] : s if var.enable_neptune
    ],
  )

  # ------------------------------------------------------------ read-only runtime

  runtime_read_statements = concat(
    [
      {
        Sid      = "DataObjectsRead"
        Effect   = "Allow"
        Action   = ["s3:GetObject"]
        Resource = local.read_prefix_object_arns
      },
      {
        Sid       = "DataBucketList"
        Effect    = "Allow"
        Action    = ["s3:ListBucket"]
        Resource  = [local.bucket_arn]
        Condition = { StringLike = { "s3:prefix" = local.read_prefix_patterns } }
      },
    ],
    [
      for s in [
        {
          Sid      = "StateTablesRead"
          Effect   = "Allow"
          Action   = ["dynamodb:GetItem", "dynamodb:Query"]
          Resource = concat(local.dynamodb_table_arns, local.dynamodb_index_arns)
        },
      ] : s if var.enable_dynamodb
    ],
    [
      for s in [
        {
          Sid      = "VectorIndexesRead"
          Effect   = "Allow"
          Action   = ["s3vectors:QueryVectors", "s3vectors:GetVectors", "s3vectors:GetIndex"]
          Resource = local.vector_index_arns
        },
      ] : s if var.enable_s3_vectors
    ],
    [
      for s in [
        {
          Sid       = "GraphOpenCypherRead"
          Effect    = "Allow"
          Action    = ["neptune-db:ReadDataViaQuery"]
          Resource  = [local.neptune_data_arn]
          Condition = { StringEquals = { "neptune-db:QueryLanguage" = "OpenCypher" } }
        },
      ] : s if var.enable_neptune
    ],
  )

  # ------------------------------------------------------------ runtime state write (tier 2)

  runtime_state_write_statements = [
    {
      Sid      = "RuntimeWrittenTablesPut"
      Effect   = "Allow"
      Action   = ["dynamodb:PutItem"]
      Resource = local.runtime_written_table_arns
    },
  ]

  # Flat action lists (known at plan time) for the precondition and the offline tests.
  loader_actions       = distinct(flatten([for s in local.loader_statements : s.Action]))
  runtime_read_actions = distinct(flatten([for s in local.runtime_read_statements : s.Action]))
}

resource "aws_iam_policy" "loader" {
  name        = "${local.name_prefix}-loader"
  description = "ScholarChain ${var.environment}: loader / integration-test access to this stack's stores only"
  policy      = jsonencode({ Version = "2012-10-17", Statement = local.loader_statements })
}

resource "aws_iam_policy" "runtime_read" {
  name        = "${local.name_prefix}-runtime-read"
  description = "ScholarChain ${var.environment}: READ-ONLY runtime access to this stack's stores only"
  policy      = jsonencode({ Version = "2012-10-17", Statement = local.runtime_read_statements })

  lifecycle {
    # Defence in depth next to the offline tests: the read-only policy can never carry a mutating
    # action, and it stays a subset of the loader policy, whatever a later edit does above.
    precondition {
      condition = alltrue([
        for a in local.runtime_read_actions :
        can(regex("^(s3:(GetObject|ListBucket)|dynamodb:(GetItem|Query)|s3vectors:(QueryVectors|GetVectors|GetIndex)|neptune-db:ReadDataViaQuery)$", a))
      ])
      error_message = "The read-only runtime policy may contain only the allowlisted read actions."
    }
    precondition {
      condition     = length(setsubtract(local.runtime_read_actions, local.loader_actions)) == 0
      error_message = "The read-only runtime policy must be a subset of the loader policy."
    }
  }
}

# Runtime-written tables only; exists with tier 2; attached to nothing unless the human names a
# role (variables.tf).
resource "aws_iam_policy" "runtime_state_write" {
  count = var.enable_dynamodb ? 1 : 0

  name        = "${local.name_prefix}-runtime-state-write"
  description = "ScholarChain ${var.environment}: PutItem on querySessions and entityLinkCache only (not attached by default)"
  policy      = jsonencode({ Version = "2012-10-17", Statement = local.runtime_state_write_statements })
}

# Optional attachments to EXISTING human-managed roles (default: none).
resource "aws_iam_role_policy_attachment" "loader" {
  for_each = var.loader_policy_role_names

  role       = each.value
  policy_arn = aws_iam_policy.loader.arn
}

resource "aws_iam_role_policy_attachment" "runtime_read" {
  for_each = var.runtime_read_policy_role_names

  role       = each.value
  policy_arn = aws_iam_policy.runtime_read.arn
}

resource "aws_iam_role_policy_attachment" "runtime_state_write" {
  for_each = var.enable_dynamodb ? var.runtime_state_write_policy_role_names : toset([])

  role       = each.value
  policy_arn = aws_iam_policy.runtime_state_write[0].arn
}
