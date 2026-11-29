# Offline tests of the Phase 7 storage test stack (`terraform test` with a MOCK aws provider: no
# credentials, no AWS call, no state file). Run from stacks/storage after
# `terraform init -backend=false` (the init downloads the provider from the public registry).
#
# Runs are `command = plan` except two that `apply` against the MOCK (nothing real is created) so
# that computed values exist. Assertions use configuration-derived values only. What a mock
# provider cannot show (that provider default_tags reach every resource, service-side behaviour,
# IAM evaluation) is NOT covered here; it needs the human's real plan.

mock_provider "aws" {
  # One run applies against the mock (tier4_graph_arn_form), after which these computed values
  # are known in the shared test state. They must then pass the provider's ARN validation.
  mock_resource "aws_iam_policy" {
    defaults = {
      arn = "arn:aws:iam::123456789012:policy/mock"
    }
  }
  mock_resource "aws_iam_role" {
    defaults = {
      arn = "arn:aws:iam::123456789012:role/mock"
    }
  }
}

variables {
  expected_account_id = "123456789012"
  environment         = "p7-storage-test"

  # Required whenever enable_neptune = true (no default in the stack). Given once here so that
  # every tier 4 run has it; it is ignored while tier 4 is off. The run
  # rejects_neptune_without_stop_deadline sets it back to null.
  neptune_stop_deadline_utc = "2030-01-15T06:00:00"
}

# ------------------------------------------------------------------ tier 1 (defaults)

run "tier1_defaults_create_s3_only" {
  command = plan

  assert {
    condition     = length(aws_dynamodb_table.state) == 0
    error_message = "defaults must create no DynamoDB table"
  }
  assert {
    condition     = length(aws_s3vectors_vector_bucket.vectors) == 0 && length(aws_s3vectors_index.index) == 0
    error_message = "defaults must create no S3 Vectors resource"
  }
  assert {
    condition = (
      length(aws_neptune_cluster.graph) == 0 &&
      length(aws_neptune_cluster_instance.graph) == 0 &&
      length(aws_neptune_subnet_group.graph) == 0 &&
      length(aws_vpc.graph) == 0 &&
      length(aws_subnet.graph) == 0 &&
      length(aws_vpc_endpoint.s3) == 0 &&
      length(aws_security_group.neptune) == 0 &&
      length(aws_security_group.graph_client) == 0 &&
      length(aws_iam_role.neptune_loader) == 0
    )
    error_message = "Neptune and its network must be absent when enable_neptune is false (the default)"
  }
  assert {
    condition     = output.neptune_endpoint == null && output.neptune_port == null && output.vector_bucket_name == null
    error_message = "disabled tiers must give null outputs"
  }
  assert {
    condition     = aws_s3_bucket.data.bucket == "scholarchain-p7-storage-test-123456789012-us-east-2"
    error_message = "data bucket name must be derived from environment, account and region"
  }
  assert {
    condition     = aws_s3_bucket.data.force_destroy == false
    error_message = "the data bucket must not be force-destroyable by default"
  }
  assert {
    condition = (
      aws_s3_bucket_public_access_block.data.block_public_acls &&
      aws_s3_bucket_public_access_block.data.block_public_policy &&
      aws_s3_bucket_public_access_block.data.ignore_public_acls &&
      aws_s3_bucket_public_access_block.data.restrict_public_buckets
    )
    error_message = "all four S3 public-access blocks must be on"
  }
  assert {
    condition     = aws_s3_bucket_versioning.data.versioning_configuration[0].status == "Enabled"
    error_message = "the data bucket must be versioned"
  }
  assert {
    condition     = aws_s3_bucket_ownership_controls.data.rule[0].object_ownership == "BucketOwnerEnforced"
    error_message = "the data bucket must enforce bucket-owner ownership (ACLs disabled)"
  }
  # Lifecycle: housekeeping only. No rule expires CURRENT object versions by age or date.
  assert {
    condition     = toset([for r in aws_s3_bucket_lifecycle_configuration.data.rule : r.id]) == toset(["expire-noncurrent-versions", "abort-incomplete-multipart-1d"])
    error_message = "exactly the two housekeeping lifecycle rules expected"
  }
  assert {
    condition = alltrue(flatten([
      for r in aws_s3_bucket_lifecycle_configuration.data.rule : [
        # `days` / `date` are provider-computed and unknown at plan with a mock, so they cannot be
        # asserted here; the delete-marker form is the one S3 does not combine with days or date.
        for e in r.expiration : e.expired_object_delete_marker == true
      ]
    ]))
    error_message = "the only expiration block allowed is orphaned delete-marker cleanup (no current-version expiry)"
  }
  assert {
    condition = alltrue([
      for r in aws_s3_bucket_lifecycle_configuration.data.rule :
      length(r.expiration) == (r.id == "expire-noncurrent-versions" ? 1 : 0) &&
      length(r.noncurrent_version_expiration) == (r.id == "expire-noncurrent-versions" ? 1 : 0) &&
      length(r.abort_incomplete_multipart_upload) == (r.id == "abort-incomplete-multipart-1d" ? 1 : 0) &&
      r.status == "Enabled"
    ])
    error_message = "lifecycle rules must be: noncurrent-version expiry + delete-marker cleanup, and multipart abort"
  }
  assert {
    condition = length(aws_s3_bucket_server_side_encryption_configuration.data.rule) == 1 && alltrue([
      for r in aws_s3_bucket_server_side_encryption_configuration.data.rule :
      r.apply_server_side_encryption_by_default[0].sse_algorithm == "AES256"
    ])
    error_message = "the data bucket must default to SSE-S3"
  }
  assert {
    condition = length(local.bucket_policy_statements) == 1 && alltrue([
      for s in local.bucket_policy_statements :
      s.Effect == "Deny" && s.Principal == "*" && s.Action == "s3:*" &&
      s.Condition.Bool["aws:SecureTransport"] == "false" &&
      toset(s.Resource) == toset([
        "arn:aws:s3:::scholarchain-p7-storage-test-123456789012-us-east-2",
        "arn:aws:s3:::scholarchain-p7-storage-test-123456789012-us-east-2/*",
      ])
    ])
    error_message = "the bucket policy must be exactly the TLS-only deny on the bucket and its objects"
  }
  assert {
    condition     = toset(values(output.data_bucket_prefixes)) == toset(["raw/", "curated/", "graph/", "semantic-context/", "reports/", "logs/"])
    error_message = "exactly the six Phase 7 prefixes expected"
  }
  assert {
    condition = (
      local.common_tags["Project"] == "ScholarChain" &&
      local.common_tags["Environment"] == "p7-storage-test" &&
      local.common_tags["Stack"] == "storage" &&
      local.common_tags["Phase"] == "7" &&
      local.common_tags["ManagedBy"] == "terraform" &&
      local.common_tags["Lifetime"] == "bounded-test" &&
      local.common_tags["CostBudget"] == "ScholarChain-Project-25"
    )
    error_message = "the cleanup / cost tags (provider default_tags) must be complete"
  }
  # Tier 1 policies name S3 only.
  assert {
    condition     = alltrue([for a in local.loader_actions : startswith(a, "s3:")]) && alltrue([for a in local.runtime_read_actions : startswith(a, "s3:")])
    error_message = "with only tier 1 enabled the policies must contain S3 actions only"
  }
  assert {
    condition = (
      length(aws_iam_role_policy_attachment.loader) == 0 &&
      length(aws_iam_role_policy_attachment.runtime_read) == 0 &&
      length(aws_iam_role_policy_attachment.runtime_state_write) == 0
    )
    error_message = "no policy may be attached to any role by default"
  }
  assert {
    condition     = length(aws_iam_policy.runtime_state_write) == 0 && output.runtime_state_write_policy_arn == null
    error_message = "the runtime state-write policy must not exist without tier 2"
  }
  # Object keys are <area prefix>runs/<runId>/<relative path>: grants end in <prefix>runs/*.
  assert {
    condition = toset(local.all_prefix_patterns) == toset([
      "raw/runs/*", "curated/runs/*", "graph/runs/*", "semantic-context/runs/*", "reports/runs/*", "logs/runs/*",
    ])
    error_message = "loader S3 scope must be the six run-scoped prefixes"
  }
  assert {
    condition = alltrue([
      for r in local.all_prefix_object_arns :
      can(regex("^arn:aws:s3:::scholarchain-p7-storage-test-123456789012-us-east-2/(raw|curated|graph|semantic-context|reports|logs)/runs/\\*$", r))
    ])
    error_message = "loader S3 object ARNs must be <bucket>/<area prefix>runs/*"
  }
}

# ------------------------------------------------------------------ tier 2

run "tier2_six_tables" {
  command = plan

  variables {
    enable_dynamodb = true
  }

  assert {
    condition = toset(keys(aws_dynamodb_table.state)) == toset([
      "runLedger", "artifactRegistry", "evidence", "entityLinkCache", "querySessions", "researcherMetrics",
    ])
    error_message = "exactly the six Phase 7 tables (storage configuration keys) expected"
  }
  assert {
    condition = toset([for t in aws_dynamodb_table.state : t.name]) == toset([
      "scholarchain-p7-storage-test-run-ledger",
      "scholarchain-p7-storage-test-artifact-registry",
      "scholarchain-p7-storage-test-evidence",
      "scholarchain-p7-storage-test-entity-link-cache",
      "scholarchain-p7-storage-test-query-sessions",
      "scholarchain-p7-storage-test-researcher-metrics",
    ])
    error_message = "table names must be scholarchain-<environment>-<suffix>"
  }
  assert {
    condition     = alltrue([for t in aws_dynamodb_table.state : t.hash_key == "pk" && t.range_key == "sk"])
    error_message = "every table must have partition key pk and sort key sk"
  }
  assert {
    condition = alltrue([
      for t in aws_dynamodb_table.state :
      alltrue([for a in t.attribute : a.type == "S"]) &&
      length(setsubtract(["pk", "sk"], [for a in t.attribute : a.name])) == 0
    ])
    error_message = "pk and sk must be declared as string attributes on every table"
  }
  assert {
    condition     = alltrue([for t in aws_dynamodb_table.state : t.billing_mode == "PAY_PER_REQUEST"])
    error_message = "every table must use on-demand billing"
  }
  assert {
    condition     = alltrue([for t in aws_dynamodb_table.state : t.server_side_encryption[0].enabled == true])
    error_message = "every table must be encrypted at rest with the KMS-backed managed key"
  }
  assert {
    condition     = alltrue([for t in aws_dynamodb_table.state : t.deletion_protection_enabled == true])
    error_message = "tables must default to deletion protection"
  }
  assert {
    condition     = alltrue([for t in aws_dynamodb_table.state : t.point_in_time_recovery[0].enabled == false])
    error_message = "point-in-time recovery is off by default in the bounded test environment"
  }
  # TTL exactly on entityLinkCache and querySessions, attribute expiresAtEpochSeconds.
  assert {
    condition = (
      toset(keys(local.dynamodb_ttl_attributes)) == toset(["entityLinkCache", "querySessions"]) &&
      alltrue([for a in values(local.dynamodb_ttl_attributes) : a == "expiresAtEpochSeconds"])
    )
    error_message = "TTL must be declared for entityLinkCache and querySessions only (attribute expiresAtEpochSeconds)"
  }
  assert {
    condition = alltrue([
      for key in ["entityLinkCache", "querySessions"] :
      aws_dynamodb_table.state[key].ttl[0].attribute_name == "expiresAtEpochSeconds" && aws_dynamodb_table.state[key].ttl[0].enabled == true
    ])
    error_message = "entityLinkCache and querySessions must have TTL enabled on expiresAtEpochSeconds"
  }
  # No other table has TTL: the dynamic ttl block is driven by ttl_attribute, which is null there.
  assert {
    condition = alltrue([
      for key in ["runLedger", "artifactRegistry", "evidence", "researcherMetrics"] :
      local.dynamodb_tables[key].ttl_attribute == null
    ])
    error_message = "runLedger, artifactRegistry, evidence and researcherMetrics must have no TTL"
  }
  assert {
    condition     = toset(keys(output.dynamodb_ttl_attributes)) == toset(["entityLinkCache", "querySessions"])
    error_message = "the TTL output must list exactly entityLinkCache and querySessions"
  }
  # GSI: runLedger bySucceededContent only (partition key succeededContentKey, no sort key, ALL).
  assert {
    condition = alltrue([
      for key, t in local.dynamodb_tables :
      key == "runLedger" ? toset([for g in t.gsis : g.name]) == toset(["bySucceededContent"]) : length(t.gsis) == 0
    ])
    error_message = "only runLedger has a GSI (bySucceededContent)"
  }
  assert {
    condition = alltrue([
      for g in local.dynamodb_tables["runLedger"].gsis :
      g.hash_key == "succeededContentKey" && g.range_key == null && g.projection_type == "ALL"
    ])
    error_message = "bySucceededContent must have partition key succeededContentKey, no sort key, projection ALL"
  }
  assert {
    condition = length(aws_dynamodb_table.state["runLedger"].global_secondary_index) == 1 && alltrue([
      for g in aws_dynamodb_table.state["runLedger"].global_secondary_index :
      g.name == "bySucceededContent" && g.projection_type == "ALL"
    ])
    error_message = "the runLedger table resource must carry exactly the GSI bySucceededContent"
  }
  assert {
    condition     = toset([for a in aws_dynamodb_table.state["runLedger"].attribute : a.name]) == toset(["pk", "sk", "succeededContentKey"])
    error_message = "runLedger must declare pk, sk and the GSI key succeededContentKey"
  }
  assert {
    condition = alltrue([
      for key in ["artifactRegistry", "evidence", "entityLinkCache", "querySessions", "researcherMetrics"] :
      toset([for a in aws_dynamodb_table.state[key].attribute : a.name]) == toset(["pk", "sk"])
    ])
    error_message = "tables without a GSI must declare only pk and sk"
  }
  assert {
    condition     = output.dynamodb_gsi_names == { runLedger = ["bySucceededContent"] }
    error_message = "the GSI output must list runLedger/bySucceededContent only"
  }
  # Runtime state-write policy: exists with tier 2, PutItem on the two runtime-written tables
  # only, attached to nothing.
  assert {
    condition = length(aws_iam_policy.runtime_state_write) == 1 && alltrue([
      for s in local.runtime_state_write_statements :
      toset(s.Action) == toset(["dynamodb:PutItem"]) &&
      toset(s.Resource) == toset([
        "arn:aws:dynamodb:us-east-2:123456789012:table/scholarchain-p7-storage-test-entity-link-cache",
        "arn:aws:dynamodb:us-east-2:123456789012:table/scholarchain-p7-storage-test-query-sessions",
      ])
    ])
    error_message = "the runtime state-write policy must be PutItem on entityLinkCache and querySessions only"
  }
  assert {
    condition     = length(aws_iam_role_policy_attachment.runtime_state_write) == 0
    error_message = "the runtime state-write policy must not be attached by default"
  }
  assert {
    condition = toset(local.dynamodb_index_arns) == toset([
      "arn:aws:dynamodb:us-east-2:123456789012:table/scholarchain-p7-storage-test-run-ledger/index/bySucceededContent",
    ])
    error_message = "the policies must name exactly the runLedger index ARN (no index wildcard)"
  }
  assert {
    condition     = length(aws_s3vectors_index.index) == 0 && length(aws_neptune_cluster.graph) == 0
    error_message = "tier 2 must not create tier 3 or tier 4 resources"
  }
}

# ------------------------------------------------------------------ tier 3

run "tier3_five_indexes" {
  command = plan

  variables {
    enable_s3_vectors = true
    vector_dimension  = 8
  }

  assert {
    condition = toset(keys(aws_s3vectors_index.index)) == toset([
      "researcher-profile-v1",
      "collaboration-community-v1",
      "paper-abstract-v1",
      "collaboration-path-v1",
      "topic-institution-summary-v1",
    ])
    error_message = "exactly the five Phase 7 index names expected"
  }
  assert {
    condition     = alltrue([for name, i in aws_s3vectors_index.index : i.index_name == name])
    error_message = "index_name must equal the fixed name"
  }
  assert {
    condition     = alltrue([for i in aws_s3vectors_index.index : i.dimension == 8 && i.distance_metric == "cosine" && i.data_type == "float32"])
    error_message = "indexes must use the dimension, metric and data type given by the variables"
  }
  assert {
    condition     = length(aws_s3vectors_vector_bucket.vectors) == 1 && aws_s3vectors_vector_bucket.vectors[0].vector_bucket_name == "scholarchain-p7-storage-test-vectors"
    error_message = "one vector bucket named scholarchain-<environment>-vectors expected"
  }
  assert {
    condition     = aws_s3vectors_vector_bucket.vectors[0].force_destroy == false
    error_message = "the vector bucket must not be force-destroyable by default"
  }
  assert {
    condition = alltrue([
      for i in aws_s3vectors_index.index :
      toset(i.metadata_configuration[0].non_filterable_metadata_keys) == toset(["textS3Uri", "textHash", "embeddingModel", "runId"])
    ])
    error_message = "every index must declare exactly textS3Uri, textHash, embeddingModel, runId as non-filterable by default"
  }
  assert {
    condition     = length(aws_dynamodb_table.state) == 0 && length(aws_neptune_cluster.graph) == 0
    error_message = "tier 3 alone must not create tier 2 or tier 4 resources"
  }
}

run "tier3_per_index_override" {
  command = plan

  variables {
    enable_s3_vectors                   = true
    vector_dimension                    = 8
    vector_non_filterable_metadata_keys = ["textS3Uri"]
    vector_index_overrides = {
      "paper-abstract-v1" = { dimension = 16, distance_metric = "euclidean" }
    }
  }

  assert {
    condition     = aws_s3vectors_index.index["paper-abstract-v1"].dimension == 16 && aws_s3vectors_index.index["paper-abstract-v1"].distance_metric == "euclidean"
    error_message = "the per-index override must apply to the named index"
  }
  assert {
    condition     = aws_s3vectors_index.index["researcher-profile-v1"].dimension == 8 && aws_s3vectors_index.index["researcher-profile-v1"].distance_metric == "cosine"
    error_message = "other indexes must keep the stack-wide settings"
  }
  assert {
    condition = alltrue([
      for i in aws_s3vectors_index.index :
      toset(i.metadata_configuration[0].non_filterable_metadata_keys) == toset(["textS3Uri"])
    ])
    error_message = "non-filterable metadata keys must come from the variable"
  }
}

# ------------------------------------------------------------------ tier 4

run "tier4_neptune_private" {
  command = plan

  variables {
    enable_neptune         = true
    neptune_engine_version = "1.4.6.0"
  }

  assert {
    condition     = length(aws_neptune_cluster.graph) == 1 && length(aws_neptune_cluster_instance.graph) == 1
    error_message = "exactly one cluster with one instance expected"
  }
  assert {
    condition     = aws_neptune_cluster.graph[0].iam_database_authentication_enabled == true && aws_neptune_cluster.graph[0].storage_encrypted == true
    error_message = "Neptune must use IAM auth and encrypted storage"
  }
  assert {
    condition     = aws_neptune_cluster.graph[0].deletion_protection == true && aws_neptune_cluster.graph[0].skip_final_snapshot == true
    error_message = "Neptune defaults: deletion protection on, no unmanaged final snapshot"
  }
  assert {
    condition     = aws_neptune_cluster_instance.graph[0].publicly_accessible == false
    error_message = "Neptune must not be publicly accessible"
  }
  assert {
    condition     = aws_neptune_cluster_instance.graph[0].instance_class == "db.t3.medium"
    error_message = "the default instance class must be the smallest allowlisted one"
  }
  assert {
    condition     = length(aws_subnet.graph) == 2 && alltrue([for s in aws_subnet.graph : s.map_public_ip_on_launch == false])
    error_message = "two isolated subnets without public IPs expected"
  }
  assert {
    condition     = toset([for s in aws_subnet.graph : s.cidr_block]) == toset(["10.71.0.0/26", "10.71.0.64/26"])
    error_message = "subnets must be the first two /26 of the VPC CIDR"
  }
  assert {
    condition     = aws_vpc_endpoint.s3[0].vpc_endpoint_type == "Gateway" && aws_vpc_endpoint.s3[0].service_name == "com.amazonaws.us-east-2.s3"
    error_message = "the only VPC endpoint must be the S3 gateway endpoint"
  }
  assert {
    condition = (
      aws_vpc_security_group_ingress_rule.neptune_from_client[0].from_port == 8182 &&
      aws_vpc_security_group_ingress_rule.neptune_from_client[0].to_port == 8182 &&
      aws_vpc_security_group_ingress_rule.neptune_from_client[0].cidr_ipv4 == null &&
      aws_vpc_security_group_ingress_rule.neptune_from_client[0].cidr_ipv6 == null
    )
    error_message = "Neptune ingress must be TCP 8182 from a security group, never from a CIDR"
  }
  assert {
    condition = alltrue([
      for s in local.neptune_loader_trust_statements :
      s.Principal.Service == "rds.amazonaws.com" && s.Condition.StringEquals["aws:SourceAccount"] == "123456789012"
    ])
    error_message = "the bulk-loader role must be trusted by the Neptune service in this account only"
  }
  assert {
    condition = alltrue(flatten([
      for s in local.neptune_loader_s3_statements : [for a in s.Action : contains(["s3:GetObject", "s3:ListBucket"], a)]
    ]))
    error_message = "the bulk-loader role must be S3 read-only"
  }
  assert {
    condition = alltrue(flatten([
      for s in local.neptune_loader_s3_statements :
      [for r in s.Resource : r == "arn:aws:s3:::scholarchain-p7-storage-test-123456789012-us-east-2" || r == "arn:aws:s3:::scholarchain-p7-storage-test-123456789012-us-east-2/graph/runs/*"]
    ]))
    error_message = "the bulk-loader role must read graph/runs/ only"
  }
  assert {
    condition = alltrue([
      for s in local.neptune_loader_s3_statements :
      toset(s.Condition.StringLike["s3:prefix"]) == toset(["graph/runs/*"])
      if s.Sid == "ListGraphPrefix"
    ])
    error_message = "the bulk-loader role may list graph/runs/ only"
  }
  assert {
    condition     = output.neptune_port == 8182
    error_message = "the Neptune port output must be 8182"
  }
  # S3 gateway endpoint policy: read-only, the data bucket only.
  assert {
    condition = length(jsondecode(aws_vpc_endpoint.s3[0].policy).Statement) == 1 && alltrue([
      for s in jsondecode(aws_vpc_endpoint.s3[0].policy).Statement :
      s.Effect == "Allow" &&
      toset(s.Action) == toset(["s3:GetObject", "s3:ListBucket"]) &&
      toset(s.Resource) == toset([
        "arn:aws:s3:::scholarchain-p7-storage-test-123456789012-us-east-2",
        "arn:aws:s3:::scholarchain-p7-storage-test-123456789012-us-east-2/*",
      ])
    ])
    error_message = "the S3 gateway endpoint policy must allow only read on the data bucket"
  }
  # Neptune security group egress: one rule, TCP 443 to a prefix list (the S3 gateway endpoint's),
  # never a CIDR or another security group.
  assert {
    condition = (
      length(aws_vpc_security_group_egress_rule.neptune_to_s3) == 1 &&
      aws_vpc_security_group_egress_rule.neptune_to_s3[0].ip_protocol == "tcp" &&
      aws_vpc_security_group_egress_rule.neptune_to_s3[0].from_port == 443 &&
      aws_vpc_security_group_egress_rule.neptune_to_s3[0].to_port == 443 &&
      aws_vpc_security_group_egress_rule.neptune_to_s3[0].cidr_ipv4 == null &&
      aws_vpc_security_group_egress_rule.neptune_to_s3[0].cidr_ipv6 == null &&
      aws_vpc_security_group_egress_rule.neptune_to_s3[0].referenced_security_group_id == null
    )
    error_message = "the Neptune group's egress must be TCP 443 to the S3 prefix list only"
  }
  assert {
    condition = (
      aws_vpc_security_group_egress_rule.client_to_neptune[0].from_port == 8182 &&
      aws_vpc_security_group_egress_rule.client_to_neptune[0].to_port == 8182 &&
      aws_vpc_security_group_egress_rule.client_to_neptune[0].cidr_ipv4 == null &&
      aws_vpc_security_group_egress_rule.client_to_neptune[0].cidr_ipv6 == null &&
      aws_vpc_security_group_egress_rule.client_to_neptune[0].prefix_list_id == null
    )
    error_message = "the graph-client group's only egress must be TCP 8182 to a security group"
  }
  assert {
    condition     = length(aws_default_security_group.graph) == 1
    error_message = "the VPC's default security group must be managed (locked down) by this stack"
  }
}

# Applied against the MOCK provider (creates nothing real) so that computed values exist: the
# neptune-db resource ARN form used by the Graph statements.
run "tier4_graph_arn_form" {
  command = apply

  variables {
    enable_neptune         = true
    neptune_engine_version = "1.4.6.0"
  }

  # Mocked computed values must still pass the provider's own argument validation.
  override_resource {
    target = aws_iam_role.neptune_loader
    values = {
      arn = "arn:aws:iam::123456789012:role/scholarchain-p7-storage-test-neptune-loader"
    }
  }

  # The two policies are CREATED in the shared test state by this run (the first apply), so their
  # distinct ARNs are fixed here; the later run test_roles_carry_the_right_policy relies on them.
  override_resource {
    target = aws_iam_policy.loader
    values = {
      arn = "arn:aws:iam::123456789012:policy/scholarchain-p7-storage-test-loader"
    }
  }
  override_resource {
    target = aws_iam_policy.runtime_read
    values = {
      arn = "arn:aws:iam::123456789012:policy/scholarchain-p7-storage-test-runtime-read"
    }
  }

  override_resource {
    target = aws_neptune_cluster.graph
    values = {
      cluster_resource_id = "cluster-MOCKRESOURCEID"
      endpoint            = "mock.cluster-abc.us-east-2.neptune.amazonaws.com"
      reader_endpoint     = "mock.cluster-ro-abc.us-east-2.neptune.amazonaws.com"
    }
  }

  assert {
    condition     = local.neptune_data_arn == "arn:aws:neptune-db:us-east-2:123456789012:cluster-MOCKRESOURCEID/*"
    error_message = "the neptune-db data ARN must be arn:aws:neptune-db:<region>:<account>:<cluster resource id>/*"
  }
  assert {
    condition = alltrue([
      for s in concat(local.loader_statements, local.runtime_read_statements) :
      toset(s.Resource) == toset(["arn:aws:neptune-db:us-east-2:123456789012:cluster-MOCKRESOURCEID/*"])
      if startswith(s.Sid, "Graph")
    ])
    error_message = "every Graph statement must name exactly this cluster's neptune-db ARN"
  }
  assert {
    condition     = length([for s in local.loader_statements : s if startswith(s.Sid, "Graph")]) == 2 && length([for s in local.runtime_read_statements : s if startswith(s.Sid, "Graph")]) == 1
    error_message = "two Graph statements in the loader policy and one in the read-only policy expected"
  }
  assert {
    condition     = output.neptune_cluster_resource_id == "cluster-MOCKRESOURCEID"
    error_message = "the cluster resource id output must be the cluster's"
  }
  # Bulk-load wiring (completion round): the role named in a load request is the role associated
  # with the cluster, and the S3 gateway endpoint is on the route table of BOTH Neptune subnets.
  assert {
    condition     = toset(aws_neptune_cluster.graph[0].iam_roles) == toset(["arn:aws:iam::123456789012:role/scholarchain-p7-storage-test-neptune-loader"])
    error_message = "the cluster must be associated with exactly the bulk-loader role"
  }
  assert {
    condition     = output.neptune_loader_role_arn == "arn:aws:iam::123456789012:role/scholarchain-p7-storage-test-neptune-loader" && output.storage_live_config.neptune.loaderRoleArn == output.neptune_loader_role_arn
    error_message = "the loader-role output (iamRoleArn of a load request) must be the associated role"
  }
  assert {
    condition     = toset(aws_vpc_endpoint.s3[0].route_table_ids) == toset([aws_route_table.graph[0].id])
    error_message = "the S3 gateway endpoint must be attached to the Neptune route table"
  }
  assert {
    condition = (
      alltrue([for a in aws_route_table_association.graph : a.route_table_id == aws_route_table.graph[0].id]) &&
      toset([for a in aws_route_table_association.graph : a.subnet_id]) == toset(aws_subnet.graph[*].id) &&
      toset(aws_neptune_subnet_group.graph[0].subnet_ids) == toset(aws_subnet.graph[*].id)
    )
    error_message = "both Neptune subnets (the subnet group's) must use the route table that has the S3 endpoint"
  }
  assert {
    condition     = aws_vpc_security_group_egress_rule.neptune_to_s3[0].prefix_list_id == aws_vpc_endpoint.s3[0].prefix_list_id && toset(aws_neptune_cluster.graph[0].vpc_security_group_ids) == toset([aws_security_group.neptune[0].id])
    error_message = "the cluster's only security group must allow 443 to the S3 endpoint's prefix list"
  }
  assert {
    condition     = output.storage_live_config.neptune.endpoint == "mock.cluster-abc.us-east-2.neptune.amazonaws.com"
    error_message = "live config: the Neptune endpoint must be the cluster endpoint"
  }
}

# ------------------------------------------------------------------ IAM, all tiers on

run "policies_all_tiers" {
  command = plan

  variables {
    enable_dynamodb        = true
    enable_s3_vectors      = true
    vector_dimension       = 8
    enable_neptune         = true
    neptune_engine_version = "1.4.6.0"
  }

  # READ-ONLY runtime policy: allowlist, and no mutating verb in any action name.
  assert {
    condition = toset(local.runtime_read_actions) == toset([
      "s3:GetObject",
      "s3:ListBucket",
      "dynamodb:GetItem",
      "dynamodb:Query",
      "s3vectors:QueryVectors",
      "s3vectors:GetVectors",
      "s3vectors:GetIndex",
      "neptune-db:ReadDataViaQuery",
    ])
    error_message = "the read-only runtime policy must contain exactly the allowlisted read actions"
  }
  assert {
    condition     = length(setsubtract(local.runtime_read_actions, local.loader_actions)) == 0 && length(local.runtime_read_actions) < length(local.loader_actions)
    error_message = "the read-only runtime policy must be a strict subset of the loader policy"
  }
  assert {
    condition = alltrue([
      for a in local.runtime_read_actions :
      !can(regex("(?i)(\\*|put|delete|update|write|create|batchwrite|start|cancel|reset|abort|tag|attach|pass|manage)", a))
    ])
    error_message = "the read-only runtime policy must contain no write, delete or admin action and no wildcard"
  }
  assert {
    condition     = alltrue([for s in local.runtime_read_statements : s.Effect == "Allow"])
    error_message = "read-only statements are plain allows"
  }
  # The runtime reads no raw/ and no logs/ objects by default.
  assert {
    condition     = toset(local.read_prefix_patterns) == toset(["curated/runs/*", "graph/runs/*", "semantic-context/runs/*", "reports/runs/*"])
    error_message = "the read-only policy must be limited to the run-scoped runtime read prefixes"
  }
  # Loader policy: EXACTLY the actions the storage adapters call; no delete, no wildcard.
  assert {
    condition = toset(local.loader_actions) == toset([
      "s3:GetObject",
      "s3:PutObject",
      "s3:ListBucket",
      "dynamodb:GetItem",
      "dynamodb:Query",
      "dynamodb:PutItem",
      "s3vectors:PutVectors",
      "s3vectors:GetVectors",
      "s3vectors:QueryVectors",
      "s3vectors:GetIndex",
      "neptune-db:ReadDataViaQuery",
      "neptune-db:StartLoaderJob",
      "neptune-db:GetLoaderJobStatus",
    ])
    error_message = "the loader policy must contain exactly the adapter actions"
  }
  # s3:ListBucket: plain StringLike on s3:prefix in both policies (an unprefixed listing is
  # denied); never the fail-open IfExists form.
  assert {
    condition = alltrue([
      for s in concat(local.loader_statements, local.runtime_read_statements) :
      toset(keys(s.Condition)) == toset(["StringLike"]) && toset(keys(s.Condition.StringLike)) == toset(["s3:prefix"])
      if s.Sid == "DataBucketList"
    ])
    error_message = "s3:ListBucket must be conditioned by plain StringLike on s3:prefix only"
  }
  assert {
    condition = alltrue([
      for s in local.loader_statements :
      toset(s.Condition.StringLike["s3:prefix"]) == toset(["raw/runs/*", "curated/runs/*", "graph/runs/*", "semantic-context/runs/*", "reports/runs/*", "logs/runs/*"])
      if s.Sid == "DataBucketList"
    ])
    error_message = "the loader may list the six run-scoped prefixes only"
  }
  assert {
    condition = alltrue([
      for s in local.runtime_read_statements :
      toset(s.Condition.StringLike["s3:prefix"]) == toset(["curated/runs/*", "graph/runs/*", "semantic-context/runs/*", "reports/runs/*"])
      if s.Sid == "DataBucketList"
    ])
    error_message = "the runtime may list its four run-scoped prefixes only (no raw/, no logs/)"
  }
  assert {
    condition = alltrue([
      for s in concat(local.loader_statements, local.runtime_read_statements) :
      toset(s.Action) == toset(["s3:ListBucket"]) && toset(s.Resource) == toset(["arn:aws:s3:::scholarchain-p7-storage-test-123456789012-us-east-2"])
      if s.Sid == "DataBucketList"
    ])
    error_message = "the ListBucket statements must carry only s3:ListBucket on the data bucket"
  }
  assert {
    condition     = alltrue([for a in local.loader_actions : !can(regex("(?i)(\\*|delete)", a))])
    error_message = "the loader policy must contain no delete action and no wildcard"
  }
  # DynamoDB resources: the six tables plus exactly the runLedger index.
  assert {
    condition = alltrue([
      for s in concat(local.loader_statements, local.runtime_read_statements) :
      length(s.Resource) == 7 && contains(s.Resource, "arn:aws:dynamodb:us-east-2:123456789012:table/scholarchain-p7-storage-test-run-ledger/index/bySucceededContent")
      if contains(["StateTablesReadWrite", "StateTablesRead"], s.Sid)
    ])
    error_message = "DynamoDB statements must name the six tables and the runLedger index only"
  }
  # Resources: only this stack's own bucket prefixes, tables and indexes (no "*" resource).
  assert {
    condition = alltrue(flatten([
      for s in local.loader_statements : [
        for r in s.Resource : r != "*"
      ] if !startswith(s.Sid, "Graph")
    ]))
    error_message = "no loader statement may use a wildcard resource"
  }
  assert {
    condition = toset(local.vector_index_arns) == toset([
      "arn:aws:s3vectors:us-east-2:123456789012:bucket/scholarchain-p7-storage-test-vectors/index/researcher-profile-v1",
      "arn:aws:s3vectors:us-east-2:123456789012:bucket/scholarchain-p7-storage-test-vectors/index/collaboration-community-v1",
      "arn:aws:s3vectors:us-east-2:123456789012:bucket/scholarchain-p7-storage-test-vectors/index/paper-abstract-v1",
      "arn:aws:s3vectors:us-east-2:123456789012:bucket/scholarchain-p7-storage-test-vectors/index/collaboration-path-v1",
      "arn:aws:s3vectors:us-east-2:123456789012:bucket/scholarchain-p7-storage-test-vectors/index/topic-institution-summary-v1",
    ])
    error_message = "the policies must name exactly the five index ARNs"
  }
  assert {
    condition = alltrue([
      for s in concat(local.loader_statements, local.runtime_read_statements) :
      s.Condition.StringEquals["neptune-db:QueryLanguage"] == "OpenCypher"
      if s.Sid == "GraphOpenCypherRead"
    ])
    error_message = "Neptune query actions must be limited to openCypher"
  }
}

run "runtime_state_write_attachment_is_explicit" {
  command = plan

  variables {
    enable_dynamodb                       = true
    runtime_state_write_policy_role_names = ["example-runtime-role"]
  }

  assert {
    condition     = toset(keys(aws_iam_role_policy_attachment.runtime_state_write)) == toset(["example-runtime-role"])
    error_message = "the runtime state-write policy must be attached to exactly the named roles"
  }
  # Attaching it never changes the read-only policy itself.
  assert {
    condition     = alltrue([for a in local.runtime_read_actions : !can(regex("(?i)(put|delete|update|write)", a))])
    error_message = "the read-only policy must stay read-only"
  }
}

run "rejects_state_write_attachment_without_tier2" {
  command = plan

  variables {
    runtime_state_write_policy_role_names = ["example-runtime-role"]
  }

  expect_failures = [var.runtime_state_write_policy_role_names]
}

run "teardown_switch" {
  command = plan

  variables {
    enable_dynamodb        = true
    enable_s3_vectors      = true
    vector_dimension       = 8
    enable_neptune         = true
    neptune_engine_version = "1.4.6.0"
    allow_destroy          = true
  }

  assert {
    condition = (
      aws_s3_bucket.data.force_destroy == true &&
      aws_s3vectors_vector_bucket.vectors[0].force_destroy == true &&
      alltrue([for t in aws_dynamodb_table.state : t.deletion_protection_enabled == false]) &&
      aws_neptune_cluster.graph[0].deletion_protection == false
    )
    error_message = "allow_destroy = true must release every data-protection setting"
  }
}

run "policy_attachments_are_explicit" {
  command = plan

  variables {
    loader_policy_role_names       = ["example-loader-role"]
    runtime_read_policy_role_names = ["example-runtime-role"]
  }

  assert {
    condition     = toset(keys(aws_iam_role_policy_attachment.loader)) == toset(["example-loader-role"]) && toset(keys(aws_iam_role_policy_attachment.runtime_read)) == toset(["example-runtime-role"])
    error_message = "policies must be attached to exactly the named roles"
  }
}

# ------------------------------------------------------------------ variable validation

run "rejects_other_environment" {
  command = plan

  variables {
    environment = "prod"
  }

  expect_failures = [var.environment]
}

run "rejects_other_region" {
  command = plan

  variables {
    region = "us-east-1"
  }

  expect_failures = [var.region]
}

run "rejects_vectors_without_dimension" {
  command = plan

  variables {
    enable_s3_vectors = true
  }

  expect_failures = [var.vector_dimension]
}

run "rejects_neptune_without_engine_version" {
  command = plan

  variables {
    enable_neptune = true
  }

  expect_failures = [var.neptune_engine_version]
}

run "rejects_large_neptune_instance" {
  command = plan

  variables {
    enable_neptune         = true
    neptune_engine_version = "1.4.6.0"
    neptune_instance_class = "db.r8g.xlarge"
  }

  expect_failures = [var.neptune_instance_class]
}

run "rejects_missing_table" {
  command = plan

  variables {
    dynamodb_tables = {
      runLedger = { name_suffix = "run-ledger" }
    }
  }

  expect_failures = [var.dynamodb_tables]
}

run "rejects_role_with_both_policies" {
  command = plan

  variables {
    loader_policy_role_names       = ["same-role"]
    runtime_read_policy_role_names = ["same-role"]
  }

  expect_failures = [var.runtime_read_policy_role_names]
}

# ------------------------------------------------------------------ S3 missing-object probe scope
#
# Completion round, 2026-11-28. The adapter disambiguates a 403 on GET/HEAD with one ListObjectsV2
# whose prefix is the EXACT object key. These assertions evaluate the policy TEXT the way IAM
# evaluates plain StringLike on s3:prefix for patterns of the form "<literal>*" (the request value
# must start with the literal). They prove nothing about the S3 service itself.

run "s3_exact_key_listing_probe_scope" {
  command = plan

  # Every pattern is "<literal>*" with no other wildcard, so the prefix emulation below is exact.
  assert {
    condition = alltrue([
      for p in concat(local.all_prefix_patterns, local.read_prefix_patterns) :
      endswith(p, "runs/*") && !can(regex("[*?]", trimsuffix(p, "*")))
    ])
    error_message = "every listing pattern must be '<area prefix>runs/*' with exactly one trailing wildcard"
  }
  # Loader: a listing whose prefix is a full object key is allowed in each of the six areas.
  assert {
    condition = alltrue([
      for key in [
        "raw/runs/run-00000000-0000-4000-8000-000000000000/a.json",
        "curated/runs/run-00000000-0000-4000-8000-000000000000/load-exchange/x/part-0.jsonl",
        "graph/runs/run-00000000-0000-4000-8000-000000000000/neptune/csv/vertex-Work-0.csv.gz",
        "semantic-context/runs/run-00000000-0000-4000-8000-000000000000/texts/chunk-v1-ab.txt",
        "reports/runs/run-00000000-0000-4000-8000-000000000000/run-manifest.json",
        "logs/runs/run-00000000-0000-4000-8000-000000000000/x.log",
      ] :
      anytrue([for p in local.all_prefix_patterns : startswith(key, trimsuffix(p, "*"))])
    ])
    error_message = "the loader must be allowed an exact-key listing under every area it may read"
  }
  # Runtime-read: allowed for its four read areas ...
  assert {
    condition = alltrue([
      for key in [
        "curated/runs/run-00000000-0000-4000-8000-000000000000/source-export/x/export-manifest.json",
        "graph/runs/run-00000000-0000-4000-8000-000000000000/neptune/neptune-bulk-load-manifest.json",
        "semantic-context/runs/run-00000000-0000-4000-8000-000000000000/texts-index.jsonl",
        "reports/runs/run-00000000-0000-4000-8000-000000000000/load-report.json",
      ] :
      anytrue([for p in local.read_prefix_patterns : startswith(key, trimsuffix(p, "*"))])
    ])
    error_message = "runtime-read must be allowed an exact-key listing under each of its read areas"
  }
  # ... and denied for raw/ and logs/ keys: the probe then fails, and the 403 stays an access error.
  assert {
    condition = alltrue([
      for key in [
        "raw/runs/run-00000000-0000-4000-8000-000000000000/a.json",
        "logs/runs/run-00000000-0000-4000-8000-000000000000/x.log",
      ] :
      !anytrue([for p in local.read_prefix_patterns : startswith(key, trimsuffix(p, "*"))])
    ])
    error_message = "runtime-read must NOT be able to probe raw/ or logs/ keys"
  }
  # Neither policy admits an empty, area-only, slash-less, sibling or root-level listing prefix.
  assert {
    condition = alltrue([
      for prefix in ["", "/", "curated/", "curated/runs", "curated/runsx/a", "curatedx/runs/a", "runs/a", "reports", "x/curated/runs/a"] :
      !anytrue([for p in concat(local.all_prefix_patterns, local.read_prefix_patterns) : startswith(prefix, trimsuffix(p, "*"))])
    ])
    error_message = "no listing outside '<area prefix>runs/' may pass (prefix-strict ListBucket)"
  }
  # One-to-one: every object ARN a policy may GET is "<bucket arn>/<one of ITS listing patterns>",
  # so no readable area lacks the listing grant the probe needs (and no listing exceeds the reads).
  assert {
    condition     = toset(local.all_prefix_object_arns) == toset([for p in local.all_prefix_patterns : "arn:aws:s3:::scholarchain-p7-storage-test-123456789012-us-east-2/${p}"])
    error_message = "loader: object scope and listing scope must be the same prefixes"
  }
  assert {
    condition     = toset(local.read_prefix_object_arns) == toset([for p in local.read_prefix_patterns : "arn:aws:s3:::scholarchain-p7-storage-test-123456789012-us-east-2/${p}"])
    error_message = "runtime-read: object scope and listing scope must be the same prefixes"
  }
  assert {
    condition = alltrue([
      for s in local.loader_statements : toset(s.Resource) == toset(local.all_prefix_object_arns) && toset(s.Action) == toset(["s3:GetObject", "s3:PutObject"])
      if s.Sid == "DataObjectsReadWrite"
      ]) && alltrue([
      for s in local.runtime_read_statements : toset(s.Resource) == toset(local.read_prefix_object_arns) && toset(s.Action) == toset(["s3:GetObject"])
      if s.Sid == "DataObjectsRead"
    ])
    error_message = "the object statements must use exactly the same prefix lists as the listing conditions"
  }
  # The statements really carry those lists, with no second operator (no IfExists, no Null, no
  # s3:delimiter / s3:max-keys key) and exactly one ListBucket statement per policy.
  assert {
    condition = (
      length([for s in local.loader_statements : s if contains(s.Action, "s3:ListBucket")]) == 1 &&
      length([for s in local.runtime_read_statements : s if contains(s.Action, "s3:ListBucket")]) == 1 &&
      alltrue([
        for s in local.loader_statements :
        keys(s.Condition) == ["StringLike"] && keys(s.Condition.StringLike) == ["s3:prefix"] && toset(s.Condition.StringLike["s3:prefix"]) == toset(local.all_prefix_patterns)
        if contains(s.Action, "s3:ListBucket")
      ]) &&
      alltrue([
        for s in local.runtime_read_statements :
        keys(s.Condition) == ["StringLike"] && keys(s.Condition.StringLike) == ["s3:prefix"] && toset(s.Condition.StringLike["s3:prefix"]) == toset(local.read_prefix_patterns)
        if contains(s.Action, "s3:ListBucket")
      ])
    )
    error_message = "each policy must have ONE ListBucket statement conditioned by plain StringLike on s3:prefix only"
  }
  # The runtime listing scope is a strict subset of the loader's.
  assert {
    condition     = length(setsubtract(local.read_prefix_patterns, local.all_prefix_patterns)) == 0 && length(local.read_prefix_patterns) < length(local.all_prefix_patterns)
    error_message = "runtime-read listing prefixes must be a strict subset of the loader's"
  }
  # Defaults of this round's additions: nothing new exists.
  assert {
    condition = (
      length(aws_iam_role.test_loader) == 0 &&
      length(aws_iam_role.test_runtime_read) == 0 &&
      length(aws_iam_role_policy_attachment.test_loader) == 0 &&
      length(aws_iam_role_policy_attachment.test_runtime_read) == 0 &&
      output.test_loader_role_arn == null &&
      output.test_runtime_read_role_arn == null
    )
    error_message = "the test roles must not exist by default"
  }
  assert {
    condition = (
      length(aws_instance.ssm_host) == 0 &&
      length(aws_vpc_endpoint.ssm) == 0 &&
      length(aws_iam_role.ssm_host) == 0 &&
      length(aws_internet_gateway.graph) == 0 &&
      length(aws_route.graph_default) == 0 &&
      length(aws_vpc_security_group_ingress_rule.neptune_from_public_client) == 0 &&
      output.neptune_client_access == null &&
      output.neptune_ssm_port_forward == null
    )
    error_message = "no client access path resource may exist by default"
  }
  # The live-configuration output: complete for tier 1, null / empty for disabled tiers, no secret.
  assert {
    condition = (
      output.storage_live_config.application.region == "us-east-2" &&
      toset(keys(output.storage_live_config.storage.layout)) == toset(["raw", "curated", "graph", "semanticContext", "reports", "logs"]) &&
      alltrue([for a in values(output.storage_live_config.storage.layout) : a.bucket == "scholarchain-p7-storage-test-123456789012-us-east-2"]) &&
      output.storage_live_config.storage.layout.semanticContext.prefix == "semantic-context/" &&
      length(output.storage_live_config.dynamoTables) == 0 &&
      output.storage_live_config.s3Vectors.vectorBucket == null &&
      length(output.storage_live_config.s3Vectors.indexNames) == 0 &&
      output.storage_live_config.neptune.endpoint == null &&
      output.storage_live_config.neptune.loaderRoleArn == null &&
      output.storage_live_config.neptune.bulkLoadS3Prefix == null
    )
    error_message = "storage_live_config must carry the tier 1 layout and nothing for disabled tiers"
  }
}

# ------------------------------------------------------------------ Neptune bulk-load path

run "tier4_bulk_load_path_defaults" {
  command = plan

  variables {
    enable_neptune         = true
    neptune_engine_version = "1.4.6.0"
  }

  # Strict by default: two S3 statements, trust with the confused-deputy condition, no fallback.
  assert {
    condition     = [for s in local.neptune_loader_s3_statements : s.Sid] == ["ReadGraphLoadFiles", "ListGraphPrefix"]
    error_message = "by default the bulk-loader role has exactly the two graph/runs/ statements"
  }
  assert {
    condition = length(local.neptune_loader_trust_statements) == 1 && alltrue([
      for s in local.neptune_loader_trust_statements :
      s.Effect == "Allow" && s.Action == "sts:AssumeRole" && keys(s.Principal) == ["Service"] && s.Principal.Service == "rds.amazonaws.com"
    ])
    error_message = "the bulk-loader role must be assumable by the Neptune (RDS) service principal only"
  }
  assert {
    condition     = aws_iam_role.neptune_loader[0].max_session_duration == 3600 && aws_iam_role.neptune_loader[0].name == "scholarchain-p7-storage-test-neptune-loader"
    error_message = "bulk-loader role name / session length"
  }
  # A bulk-load source "s3://<bucket>/graph/runs/<runId>/neptune/csv/" is listable by the role;
  # no other area is.
  assert {
    condition = alltrue([
      for s in local.neptune_loader_s3_statements :
      alltrue([for p in s.Condition.StringLike["s3:prefix"] : startswith("graph/runs/run-00000000-0000-4000-8000-000000000000/neptune/csv/", trimsuffix(p, "*"))]) &&
      !anytrue([for p in s.Condition.StringLike["s3:prefix"] : startswith("curated/runs/x/", trimsuffix(p, "*")) || startswith("", trimsuffix(p, "*")) || startswith("graph/", trimsuffix(p, "*"))])
      if s.Sid == "ListGraphPrefix"
    ])
    error_message = "the bulk-loader role must list load sources under graph/runs/ and nothing else"
  }
  assert {
    condition     = output.neptune_bulk_load_s3_prefix == "s3://scholarchain-p7-storage-test-123456789012-us-east-2/graph/" && output.storage_live_config.neptune.bulkLoadS3Prefix == output.neptune_bulk_load_s3_prefix
    error_message = "the bulk-load S3 prefix output must be s3://<data bucket>/graph/"
  }
  assert {
    condition     = output.storage_live_config.neptune.port == 8182 && output.storage_live_config.neptune.iamAuth == true && output.storage_live_config.neptune.clientAccess == "none"
    error_message = "live config: Neptune port 8182, IAM auth on, no client access path by default"
  }
  # The loader principal may start and poll a load; the read-only principal may not.
  assert {
    condition = (
      contains(local.loader_actions, "neptune-db:StartLoaderJob") &&
      contains(local.loader_actions, "neptune-db:GetLoaderJobStatus") &&
      !contains(local.runtime_read_actions, "neptune-db:StartLoaderJob") &&
      !contains(local.runtime_read_actions, "neptune-db:GetLoaderJobStatus") &&
      !contains(local.loader_actions, "iam:PassRole")
    )
    error_message = "only the loader policy carries the two loader-job actions (and no iam:PassRole)"
  }
  # Default access path "none": Neptune private, no gateway, no instance, no interface endpoint.
  assert {
    condition = (
      aws_neptune_cluster_instance.graph[0].publicly_accessible == false &&
      length(aws_internet_gateway.graph) == 0 &&
      length(aws_route.graph_default) == 0 &&
      length(aws_instance.ssm_host) == 0 &&
      length(aws_vpc_endpoint.ssm) == 0 &&
      output.neptune_client_access == "none"
    )
    error_message = "enable_neptune alone must not create any client access path"
  }
  assert {
    condition     = length(aws_route_table.graph) == 1 && length(aws_route_table_association.graph) == 2
    error_message = "one route table associated with both Neptune subnets expected"
  }
}

run "tier4_bulk_load_fallbacks_are_explicit" {
  command = plan

  variables {
    enable_neptune                              = true
    neptune_engine_version                      = "1.4.6.0"
    neptune_loader_trust_require_source_account = false
    neptune_loader_bucket_wide_list_fallback    = true
  }

  assert {
    condition = alltrue([
      for s in local.neptune_loader_trust_statements :
      s.Principal.Service == "rds.amazonaws.com" && !contains(keys(s), "Condition")
    ])
    error_message = "the trust fallback removes only the SourceAccount condition"
  }
  assert {
    condition = [for s in local.neptune_loader_s3_statements : s.Sid] == ["ReadGraphLoadFiles", "ListGraphPrefix", "BucketLevelReadFallback"] && alltrue([
      for s in local.neptune_loader_s3_statements :
      toset(s.Action) == toset(["s3:ListBucket", "s3:GetBucketLocation"]) && toset(s.Resource) == toset(["arn:aws:s3:::scholarchain-p7-storage-test-123456789012-us-east-2"])
      if s.Sid == "BucketLevelReadFallback"
    ])
    error_message = "the list fallback adds bucket-level ListBucket + GetBucketLocation on the data bucket only"
  }
  # Even with the fallback: read-only, and object reads stay under graph/runs/.
  assert {
    condition = alltrue(flatten([
      for s in local.neptune_loader_s3_statements : [for a in s.Action : contains(["s3:GetObject", "s3:ListBucket", "s3:GetBucketLocation"], a)]
      ])) && alltrue([
      for s in local.neptune_loader_s3_statements :
      s.Resource == ["arn:aws:s3:::scholarchain-p7-storage-test-123456789012-us-east-2/graph/runs/*"]
      if contains(s.Action, "s3:GetObject")
    ])
    error_message = "the fallback must not widen object reads or add a write action"
  }
  assert {
    condition = alltrue([
      for s in local.s3_endpoint_policy_statements :
      toset(s.Action) == toset(["s3:GetObject", "s3:ListBucket", "s3:GetBucketLocation"])
    ])
    error_message = "with the fallback the endpoint policy adds s3:GetBucketLocation only"
  }
}

# ------------------------------------------------------------------ Neptune client access paths

run "tier4_access_ssm_port_forward" {
  command = plan

  variables {
    enable_neptune         = true
    neptune_engine_version = "1.4.6.0"
    neptune_client_access  = "ssm_port_forward"
  }

  # Neptune itself stays private; IAM auth stays on; no internet gateway, no default route.
  assert {
    condition = (
      aws_neptune_cluster_instance.graph[0].publicly_accessible == false &&
      aws_neptune_cluster.graph[0].iam_database_authentication_enabled == true &&
      length(aws_internet_gateway.graph) == 0 &&
      length(aws_route.graph_default) == 0 &&
      length(aws_vpc_security_group_ingress_rule.neptune_from_public_client) == 0
    )
    error_message = "ssm_port_forward must leave Neptune private with IAM auth and no internet route"
  }
  # The host: smallest type, no public IP, no key pair, IMDSv2, encrypted root volume.
  assert {
    condition = (
      length(aws_instance.ssm_host) == 1 &&
      aws_instance.ssm_host[0].instance_type == "t4g.nano" &&
      aws_instance.ssm_host[0].associate_public_ip_address == false &&
      aws_instance.ssm_host[0].monitoring == false &&
      aws_instance.ssm_host[0].metadata_options[0].http_tokens == "required" &&
      aws_instance.ssm_host[0].metadata_options[0].http_put_response_hop_limit == 1 &&
      aws_instance.ssm_host[0].root_block_device[0].encrypted == true &&
      aws_instance.ssm_host[0].root_block_device[0].delete_on_termination == true
    )
    error_message = "the port-forwarding host must be t4g.nano, private, IMDSv2-only, with an encrypted root volume"
  }
  assert {
    condition     = local.ssm_host_ami_parameter == "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64"
    error_message = "a t4g host must use the arm64 Amazon Linux 2023 image parameter"
  }
  # Its role: EC2 trust, the SSM core managed policy, and nothing else from this stack.
  assert {
    condition = (
      alltrue([for s in local.ssm_host_trust_statements : s.Principal.Service == "ec2.amazonaws.com" && s.Action == "sts:AssumeRole"]) &&
      length(aws_iam_role_policy_attachment.ssm_host_core) == 1 &&
      aws_iam_role_policy_attachment.ssm_host_core[0].policy_arn == "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore" &&
      aws_iam_role_policy_attachment.ssm_host_core[0].role == "scholarchain-p7-storage-test-ssm-host"
    )
    error_message = "the host role must carry only AmazonSSMManagedInstanceCore"
  }
  # Three interface endpoints with private DNS.
  assert {
    condition = toset(keys(aws_vpc_endpoint.ssm)) == toset(["ssm", "ssmmessages", "ec2messages"]) && alltrue([
      for k, e in aws_vpc_endpoint.ssm :
      e.vpc_endpoint_type == "Interface" && e.private_dns_enabled == true && e.service_name == "com.amazonaws.us-east-2.${k}"
    ])
    error_message = "exactly the ssm, ssmmessages and ec2messages interface endpoints expected"
  }
  # Security groups: group-to-group 443 only; no CIDR, no prefix list, no ingress on the host.
  assert {
    condition = (
      aws_vpc_security_group_egress_rule.ssm_host_to_endpoints[0].from_port == 443 &&
      aws_vpc_security_group_egress_rule.ssm_host_to_endpoints[0].to_port == 443 &&
      aws_vpc_security_group_egress_rule.ssm_host_to_endpoints[0].cidr_ipv4 == null &&
      aws_vpc_security_group_egress_rule.ssm_host_to_endpoints[0].cidr_ipv6 == null &&
      aws_vpc_security_group_egress_rule.ssm_host_to_endpoints[0].prefix_list_id == null &&
      aws_vpc_security_group_ingress_rule.ssm_endpoints_from_host[0].from_port == 443 &&
      aws_vpc_security_group_ingress_rule.ssm_endpoints_from_host[0].to_port == 443 &&
      aws_vpc_security_group_ingress_rule.ssm_endpoints_from_host[0].cidr_ipv4 == null &&
      aws_vpc_security_group_ingress_rule.ssm_endpoints_from_host[0].cidr_ipv6 == null &&
      aws_vpc_security_group_ingress_rule.ssm_endpoints_from_host[0].prefix_list_id == null
    )
    error_message = "SSM security-group rules must be TCP 443 between the two groups, never a CIDR"
  }
  assert {
    condition     = output.neptune_client_access == "ssm_port_forward" && output.storage_live_config.neptune.clientAccess == "ssm_port_forward"
    error_message = "the access-path outputs must say ssm_port_forward"
  }
}

run "tier4_access_ssm_x86_image" {
  command = plan

  variables {
    enable_neptune            = true
    neptune_engine_version    = "1.4.6.0"
    neptune_client_access     = "ssm_port_forward"
    neptune_ssm_instance_type = "t3.micro"
  }

  assert {
    condition     = local.ssm_host_ami_parameter == "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64" && aws_instance.ssm_host[0].instance_type == "t3.micro"
    error_message = "a t3 host must use the x86_64 Amazon Linux 2023 image parameter"
  }
}

run "tier4_access_public_endpoint" {
  command = plan

  variables {
    enable_neptune              = true
    neptune_engine_version      = "1.4.6.0"
    neptune_client_access       = "public_endpoint"
    neptune_public_client_cidrs = ["203.0.113.10/32"]
  }

  assert {
    condition     = aws_neptune_cluster_instance.graph[0].publicly_accessible == true && aws_neptune_cluster.graph[0].iam_database_authentication_enabled == true && aws_neptune_cluster.graph[0].storage_encrypted == true
    error_message = "public_endpoint: publicly accessible instance, IAM auth and encryption still on"
  }
  assert {
    condition     = length(aws_internet_gateway.graph) == 1 && length(aws_route.graph_default) == 1 && aws_route.graph_default[0].destination_cidr_block == "0.0.0.0/0"
    error_message = "public_endpoint needs one internet gateway and one default route"
  }
  # Ingress: exactly the human-supplied /32 on 8182; never a wider range.
  assert {
    condition = toset(keys(aws_vpc_security_group_ingress_rule.neptune_from_public_client)) == toset(["203.0.113.10/32"]) && alltrue([
      for r in aws_vpc_security_group_ingress_rule.neptune_from_public_client :
      r.cidr_ipv4 == "203.0.113.10/32" && r.cidr_ipv6 == null && r.from_port == 8182 && r.to_port == 8182 && r.ip_protocol == "tcp" && r.referenced_security_group_id == null
    ])
    error_message = "public ingress must be TCP 8182 from exactly the supplied /32"
  }
  # No compute and no interface endpoint in this mode.
  assert {
    condition     = length(aws_instance.ssm_host) == 0 && length(aws_vpc_endpoint.ssm) == 0 && length(aws_iam_role.ssm_host) == 0 && output.neptune_ssm_port_forward == null
    error_message = "public_endpoint must not create the SSM host or its endpoints"
  }
  # The bulk-load path is unchanged.
  assert {
    condition     = aws_vpc_endpoint.s3[0].vpc_endpoint_type == "Gateway" && length(aws_vpc_security_group_egress_rule.neptune_to_s3) == 1
    error_message = "the S3 gateway endpoint and the Neptune egress rule must remain"
  }
}

run "rejects_public_endpoint_without_cidr" {
  command = plan

  variables {
    enable_neptune         = true
    neptune_engine_version = "1.4.6.0"
    neptune_client_access  = "public_endpoint"
  }

  expect_failures = [var.neptune_public_client_cidrs]
}

run "rejects_public_cidr_open_to_the_world" {
  command = plan

  variables {
    enable_neptune              = true
    neptune_engine_version      = "1.4.6.0"
    neptune_client_access       = "public_endpoint"
    neptune_public_client_cidrs = ["0.0.0.0/0"]
  }

  expect_failures = [var.neptune_public_client_cidrs]
}

run "rejects_public_cidr_range" {
  command = plan

  variables {
    enable_neptune              = true
    neptune_engine_version      = "1.4.6.0"
    neptune_client_access       = "public_endpoint"
    neptune_public_client_cidrs = ["203.0.113.0/24"]
  }

  expect_failures = [var.neptune_public_client_cidrs]
}

run "rejects_public_cidr_without_public_mode" {
  command = plan

  variables {
    enable_neptune              = true
    neptune_engine_version      = "1.4.6.0"
    neptune_client_access       = "ssm_port_forward"
    neptune_public_client_cidrs = ["203.0.113.10/32"]
  }

  expect_failures = [var.neptune_public_client_cidrs]
}

run "rejects_client_access_without_neptune" {
  command = plan

  variables {
    neptune_client_access = "ssm_port_forward"
  }

  expect_failures = [var.neptune_client_access]
}

run "rejects_unknown_client_access" {
  command = plan

  variables {
    enable_neptune         = true
    neptune_engine_version = "1.4.6.0"
    neptune_client_access  = "bastion_ssh"
  }

  expect_failures = [var.neptune_client_access]
}

run "rejects_large_ssm_host" {
  command = plan

  variables {
    enable_neptune            = true
    neptune_engine_version    = "1.4.6.0"
    neptune_client_access     = "ssm_port_forward"
    neptune_ssm_instance_type = "m7g.large"
  }

  expect_failures = [var.neptune_ssm_instance_type]
}

# ------------------------------------------------------------------ test roles

run "test_roles_are_bounded" {
  command = plan

  variables {
    enable_test_roles               = true
    test_role_trusted_principal_arn = "arn:aws:iam::123456789012:role/aws-reserved/sso.amazonaws.com/us-east-2/AWSReservedSSO_Example_0123456789abcdef"
  }

  assert {
    condition = (
      length(aws_iam_role.test_loader) == 1 &&
      length(aws_iam_role.test_runtime_read) == 1 &&
      aws_iam_role.test_loader[0].name == "scholarchain-p7-storage-test-test-loader" &&
      aws_iam_role.test_runtime_read[0].name == "scholarchain-p7-storage-test-test-runtime-read"
    )
    error_message = "exactly the two named test roles expected"
  }
  assert {
    condition     = aws_iam_role.test_loader[0].max_session_duration == 3600 && aws_iam_role.test_runtime_read[0].max_session_duration == 3600
    error_message = "test-role sessions must be capped at one hour"
  }
  # Trust: ONE statement, ONE principal (the human-supplied ARN), sts:AssumeRole only; no service,
  # no federation, no wildcard, no account root.
  assert {
    condition = length(local.test_role_trust_statements) == 1 && alltrue([
      for s in local.test_role_trust_statements :
      s.Effect == "Allow" && s.Action == "sts:AssumeRole" && keys(s.Principal) == ["AWS"] &&
      s.Principal.AWS == "arn:aws:iam::123456789012:role/aws-reserved/sso.amazonaws.com/us-east-2/AWSReservedSSO_Example_0123456789abcdef"
    ])
    error_message = "the test roles must trust exactly the human-supplied principal"
  }
  assert {
    condition = (
      jsondecode(aws_iam_role.test_loader[0].assume_role_policy).Statement == jsondecode(aws_iam_role.test_runtime_read[0].assume_role_policy).Statement &&
      length(jsondecode(aws_iam_role.test_loader[0].assume_role_policy).Statement) == 1 &&
      jsondecode(aws_iam_role.test_loader[0].assume_role_policy).Statement[0].Principal.AWS == "arn:aws:iam::123456789012:role/aws-reserved/sso.amazonaws.com/us-east-2/AWSReservedSSO_Example_0123456789abcdef"
    )
    error_message = "both role resources must carry that single-principal trust policy"
  }
  # One managed-policy attachment per role, to the role of the same name.
  assert {
    condition = (
      length(aws_iam_role_policy_attachment.test_loader) == 1 &&
      length(aws_iam_role_policy_attachment.test_runtime_read) == 1 &&
      aws_iam_role_policy_attachment.test_loader[0].role == "scholarchain-p7-storage-test-test-loader" &&
      aws_iam_role_policy_attachment.test_runtime_read[0].role == "scholarchain-p7-storage-test-test-runtime-read"
    )
    error_message = "each test role gets exactly one policy attachment from this stack"
  }
  # The independent attachment mechanism for existing roles is untouched.
  assert {
    condition     = length(aws_iam_role_policy_attachment.loader) == 0 && length(aws_iam_role_policy_attachment.runtime_read) == 0
    error_message = "enabling the test roles must not attach the policies to any other role"
  }
}

# Applied against the MOCK provider (creates nothing real) so that the computed policy ARNs exist:
# the loader test role gets the LOADER policy, the read-only test role the RUNTIME-READ policy.
run "test_roles_carry_the_right_policy" {
  command = apply

  variables {
    enable_test_roles               = true
    test_role_trusted_principal_arn = "arn:aws:iam::123456789012:user/example-human"
  }

  override_resource {
    target = aws_iam_policy.loader
    values = {
      arn = "arn:aws:iam::123456789012:policy/scholarchain-p7-storage-test-loader"
    }
  }
  override_resource {
    target = aws_iam_policy.runtime_read
    values = {
      arn = "arn:aws:iam::123456789012:policy/scholarchain-p7-storage-test-runtime-read"
    }
  }
  override_resource {
    target = aws_iam_role.test_loader
    values = {
      arn = "arn:aws:iam::123456789012:role/scholarchain-p7-storage-test-test-loader"
    }
  }
  override_resource {
    target = aws_iam_role.test_runtime_read
    values = {
      arn = "arn:aws:iam::123456789012:role/scholarchain-p7-storage-test-test-runtime-read"
    }
  }

  assert {
    condition     = aws_iam_role_policy_attachment.test_loader[0].policy_arn == "arn:aws:iam::123456789012:policy/scholarchain-p7-storage-test-loader"
    error_message = "the loader test role must carry the loader policy"
  }
  assert {
    condition     = aws_iam_role_policy_attachment.test_runtime_read[0].policy_arn == "arn:aws:iam::123456789012:policy/scholarchain-p7-storage-test-runtime-read"
    error_message = "the read-only test role must carry the runtime-read policy, never the loader policy"
  }
  assert {
    condition     = output.test_loader_role_arn == "arn:aws:iam::123456789012:role/scholarchain-p7-storage-test-test-loader" && output.test_runtime_read_role_arn == "arn:aws:iam::123456789012:role/scholarchain-p7-storage-test-test-runtime-read"
    error_message = "the role ARN outputs must name the two test roles"
  }
}

run "rejects_test_roles_without_principal" {
  command = plan

  variables {
    enable_test_roles = true
  }

  expect_failures = [var.test_role_trusted_principal_arn]
}

run "rejects_principal_without_test_roles" {
  command = plan

  variables {
    test_role_trusted_principal_arn = "arn:aws:iam::123456789012:role/example"
  }

  expect_failures = [var.test_role_trusted_principal_arn]
}

run "rejects_account_root_principal" {
  command = plan

  variables {
    enable_test_roles               = true
    test_role_trusted_principal_arn = "arn:aws:iam::123456789012:root"
  }

  expect_failures = [var.test_role_trusted_principal_arn]
}

run "rejects_wildcard_principal" {
  command = plan

  variables {
    enable_test_roles               = true
    test_role_trusted_principal_arn = "*"
  }

  expect_failures = [var.test_role_trusted_principal_arn]
}

run "rejects_other_account_principal" {
  command = plan

  variables {
    enable_test_roles               = true
    test_role_trusted_principal_arn = "arn:aws:iam::999999999999:role/example"
  }

  expect_failures = [var.test_role_trusted_principal_arn]
}

# ================================================================== fix round after the closure
# review (2026-11-28): session length, protection release, runtime controls, N4.

# ------------------------------------------------------------------ test-role session length

run "test_role_session_length_is_a_bounded_variable" {
  command = plan

  variables {
    enable_test_roles               = true
    test_role_trusted_principal_arn = "arn:aws:iam::123456789012:user/example-human"
    test_role_max_session_seconds   = 14400
  }

  assert {
    condition     = aws_iam_role.test_loader[0].max_session_duration == 14400 && aws_iam_role.test_runtime_read[0].max_session_duration == 14400
    error_message = "both test roles must take the session length from the variable"
  }
  assert {
    condition     = output.test_role_max_session_seconds == 14400
    error_message = "the session-length output must show the value in effect"
  }
}

run "rejects_session_shorter_than_iam_minimum" {
  command = plan

  variables {
    enable_test_roles               = true
    test_role_trusted_principal_arn = "arn:aws:iam::123456789012:user/example-human"
    test_role_max_session_seconds   = 900
  }

  expect_failures = [var.test_role_max_session_seconds]
}

run "rejects_session_longer_than_four_hours" {
  command = plan

  variables {
    enable_test_roles               = true
    test_role_trusted_principal_arn = "arn:aws:iam::123456789012:user/example-human"
    test_role_max_session_seconds   = 43200
  }

  expect_failures = [var.test_role_max_session_seconds]
}

# ------------------------------------------------------------------ deletion protection release

# Every option on, allow_destroy NOT set: every data protection is ON. No other variable (access
# mode, fallbacks, test roles, budget, deadline, snapshot choice) releases any of them.
run "protections_on_unless_allow_destroy" {
  command = plan

  variables {
    enable_dynamodb                             = true
    enable_s3_vectors                           = true
    vector_dimension                            = 8
    enable_neptune                              = true
    neptune_engine_version                      = "1.4.6.0"
    neptune_client_access                       = "ssm_port_forward"
    neptune_loader_trust_require_source_account = false
    neptune_loader_bucket_wide_list_fallback    = true
    neptune_skip_final_snapshot                 = false
    enable_test_roles                           = true
    test_role_trusted_principal_arn             = "arn:aws:iam::123456789012:user/example-human"
    enable_budget                               = true
    budget_limit_usd                            = 25
    budget_notification_email                   = "human@example.com"
  }

  assert {
    condition     = aws_neptune_cluster.graph[0].deletion_protection == true
    error_message = "Neptune cluster deletion protection must be ON unless allow_destroy = true"
  }
  assert {
    condition     = length(aws_dynamodb_table.state) == 6 && alltrue([for t in aws_dynamodb_table.state : t.deletion_protection_enabled == true])
    error_message = "all six DynamoDB tables must have deletion protection ON unless allow_destroy = true"
  }
  assert {
    condition     = aws_s3_bucket.data.force_destroy == false && aws_s3vectors_vector_bucket.vectors[0].force_destroy == false
    error_message = "the data bucket and the vector bucket must not be force-destroyable unless allow_destroy = true"
  }
  # The final-snapshot choice is independent of the protection switch.
  assert {
    condition     = aws_neptune_cluster.graph[0].skip_final_snapshot == false && aws_neptune_cluster.graph[0].final_snapshot_identifier == "scholarchain-p7-storage-test-final"
    error_message = "neptune_skip_final_snapshot = false must name the final snapshot and leave protection untouched"
  }
}

# The explicit release: allow_destroy = true alone, nothing else changed.
run "allow_destroy_alone_releases_every_protection" {
  command = plan

  variables {
    enable_dynamodb        = true
    enable_s3_vectors      = true
    vector_dimension       = 8
    enable_neptune         = true
    neptune_engine_version = "1.4.6.0"
    allow_destroy          = true
  }

  assert {
    condition = (
      aws_neptune_cluster.graph[0].deletion_protection == false &&
      alltrue([for t in aws_dynamodb_table.state : t.deletion_protection_enabled == false]) &&
      aws_s3_bucket.data.force_destroy == true &&
      aws_s3vectors_vector_bucket.vectors[0].force_destroy == true
    )
    error_message = "allow_destroy = true must release cluster and table deletion protection and allow both buckets to be emptied"
  }
  # Releasing protection is not a teardown: every resource is still planned to exist.
  assert {
    condition     = length(aws_neptune_cluster.graph) == 1 && length(aws_neptune_cluster_instance.graph) == 1 && length(aws_dynamodb_table.state) == 6 && length(aws_s3vectors_index.index) == 5
    error_message = "the release apply must keep every resource"
  }
  assert {
    condition     = aws_neptune_cluster.graph[0].skip_final_snapshot == true && aws_neptune_cluster.graph[0].final_snapshot_identifier == null
    error_message = "by default no final snapshot is taken at destroy"
  }
}

# ------------------------------------------------------------------ deadline stop (EventBridge Scheduler)

run "deadline_stop_absent_without_tier4" {
  command = plan

  assert {
    condition = (
      length(aws_scheduler_schedule.neptune_stop) == 0 &&
      length(aws_scheduler_schedule.ssm_host_stop) == 0 &&
      length(aws_iam_role.deadline_stop) == 0 &&
      length(aws_iam_role_policy.deadline_stop) == 0 &&
      output.neptune_stop_deadline_utc == null &&
      length(output.deadline_stop_schedule_names) == 0
    )
    error_message = "no schedule and no scheduler role may exist without tier 4 (a deadline value alone creates nothing)"
  }
  assert {
    condition     = length(aws_budgets_budget.account_monthly) == 0 && output.budget_name == null
    error_message = "no budget may exist by default"
  }
}

run "deadline_stop_tier4" {
  command = plan

  variables {
    enable_neptune         = true
    neptune_engine_version = "1.4.6.0"
  }

  # One one-time schedule for the cluster, none for a host that does not exist.
  assert {
    condition     = length(aws_scheduler_schedule.neptune_stop) == 1 && length(aws_scheduler_schedule.ssm_host_stop) == 0
    error_message = "tier 4 without the SSM host needs exactly the cluster stop schedule"
  }
  assert {
    condition = (
      aws_scheduler_schedule.neptune_stop[0].name == "scholarchain-p7-storage-test-neptune-stop" &&
      aws_scheduler_schedule.neptune_stop[0].schedule_expression == "at(2030-01-15T06:00:00)" &&
      aws_scheduler_schedule.neptune_stop[0].schedule_expression_timezone == "UTC" &&
      aws_scheduler_schedule.neptune_stop[0].state == "ENABLED" &&
      aws_scheduler_schedule.neptune_stop[0].action_after_completion == "NONE" &&
      aws_scheduler_schedule.neptune_stop[0].flexible_time_window[0].mode == "OFF"
    )
    error_message = "the cluster stop must be an enabled one-time at() schedule in UTC with no flexible window"
  }
  # The action is STOP on this cluster: never delete, never another identifier.
  assert {
    condition = (
      aws_scheduler_schedule.neptune_stop[0].target[0].arn == "arn:aws:scheduler:::aws-sdk:neptune:stopDBCluster" &&
      jsondecode(aws_scheduler_schedule.neptune_stop[0].target[0].input) == { DbClusterIdentifier = "scholarchain-p7-storage-test" }
    )
    error_message = "the schedule target must be StopDBCluster on this stack's cluster identifier"
  }
  assert {
    condition = (
      aws_scheduler_schedule.neptune_stop[0].target[0].retry_policy[0].maximum_retry_attempts == 5 &&
      aws_scheduler_schedule.neptune_stop[0].target[0].retry_policy[0].maximum_event_age_in_seconds == 3600
    )
    error_message = "the stop must retry at most 5 times within one hour"
  }
  # Scheduler role: trusted by the Scheduler service for this account; STOP on this cluster only.
  assert {
    condition = length(local.deadline_stop_trust_statements) == 1 && alltrue([
      for s in local.deadline_stop_trust_statements :
      s.Effect == "Allow" && s.Action == "sts:AssumeRole" && keys(s.Principal) == ["Service"] &&
      s.Principal.Service == "scheduler.amazonaws.com" && s.Condition.StringEquals["aws:SourceAccount"] == "123456789012"
    ])
    error_message = "the scheduler role must be trusted by scheduler.amazonaws.com for this account only"
  }
  assert {
    condition = length(local.deadline_stop_statements) == 1 && alltrue([
      for s in local.deadline_stop_statements :
      s.Effect == "Allow" && s.Action == ["rds:StopDBCluster"] &&
      s.Resource == ["arn:aws:rds:us-east-2:123456789012:cluster:scholarchain-p7-storage-test"]
    ])
    error_message = "without the SSM host the scheduler role may only stop this Neptune cluster"
  }
  assert {
    condition = alltrue([
      for a in local.deadline_stop_actions :
      !can(regex("(?i)(\\*|delete|start|modify|create|reboot|terminate|failover|restore|pass)", a))
    ])
    error_message = "the scheduler role must hold no delete / start / modify / terminate action and no wildcard"
  }
  assert {
    condition     = aws_iam_role.deadline_stop[0].name == "scholarchain-p7-storage-test-deadline-stop" && output.neptune_stop_deadline_utc == "2030-01-15T06:00:00"
    error_message = "scheduler role name / deadline output"
  }
}

run "deadline_stop_with_ssm_host" {
  command = plan

  variables {
    enable_neptune            = true
    neptune_engine_version    = "1.4.6.0"
    neptune_client_access     = "ssm_port_forward"
    neptune_stop_deadline_utc = "2031-12-31T23:59:59"
  }

  assert {
    condition     = length(aws_scheduler_schedule.neptune_stop) == 1 && length(aws_scheduler_schedule.ssm_host_stop) == 1
    error_message = "with the SSM host both stop schedules must exist"
  }
  assert {
    condition = (
      aws_scheduler_schedule.ssm_host_stop[0].name == "scholarchain-p7-storage-test-ssm-host-stop" &&
      aws_scheduler_schedule.ssm_host_stop[0].schedule_expression == "at(2031-12-31T23:59:59)" &&
      aws_scheduler_schedule.neptune_stop[0].schedule_expression == "at(2031-12-31T23:59:59)" &&
      aws_scheduler_schedule.ssm_host_stop[0].schedule_expression_timezone == "UTC" &&
      aws_scheduler_schedule.ssm_host_stop[0].flexible_time_window[0].mode == "OFF" &&
      aws_scheduler_schedule.ssm_host_stop[0].target[0].arn == "arn:aws:scheduler:::aws-sdk:ec2:stopInstances"
    )
    error_message = "the host stop must be a one-time at() schedule calling StopInstances at the same deadline"
  }
  assert {
    condition     = [for s in local.deadline_stop_statements : s.Sid] == ["StopThisNeptuneCluster", "StopThisPortForwardingHost"] && toset(local.deadline_stop_actions) == toset(["rds:StopDBCluster", "ec2:StopInstances"])
    error_message = "with the SSM host the scheduler role may stop the cluster and the host, nothing else"
  }
}

run "rejects_neptune_without_stop_deadline" {
  command = plan

  variables {
    enable_neptune            = true
    neptune_engine_version    = "1.4.6.0"
    neptune_stop_deadline_utc = null
  }

  expect_failures = [var.neptune_stop_deadline_utc]
}

run "rejects_deadline_with_zone_suffix" {
  command = plan

  variables {
    enable_neptune            = true
    neptune_engine_version    = "1.4.6.0"
    neptune_stop_deadline_utc = "2030-01-15T06:00:00Z"
  }

  expect_failures = [var.neptune_stop_deadline_utc]
}

run "rejects_deadline_that_is_not_a_date" {
  command = plan

  variables {
    enable_neptune            = true
    neptune_engine_version    = "1.4.6.0"
    neptune_stop_deadline_utc = "2030-13-45T06:00:00"
  }

  expect_failures = [var.neptune_stop_deadline_utc]
}

run "rejects_deadline_as_rate_expression" {
  command = plan

  variables {
    enable_neptune            = true
    neptune_engine_version    = "1.4.6.0"
    neptune_stop_deadline_utc = "rate(1 hour)"
  }

  expect_failures = [var.neptune_stop_deadline_utc]
}

# ------------------------------------------------------------------ budget notification

run "budget_is_a_notification_with_human_values" {
  command = plan

  variables {
    enable_budget             = true
    budget_limit_usd          = 25
    budget_notification_email = "human@example.com"
  }

  assert {
    condition = (
      length(aws_budgets_budget.account_monthly) == 1 &&
      aws_budgets_budget.account_monthly[0].name == "scholarchain-p7-storage-test-account-monthly" &&
      aws_budgets_budget.account_monthly[0].budget_type == "COST" &&
      aws_budgets_budget.account_monthly[0].time_unit == "MONTHLY" &&
      aws_budgets_budget.account_monthly[0].limit_amount == "25" &&
      aws_budgets_budget.account_monthly[0].limit_unit == "USD"
    )
    error_message = "one monthly USD cost budget with the human-supplied limit expected"
  }
  assert {
    condition = length(aws_budgets_budget.account_monthly[0].notification) == 4 && alltrue([
      for n in aws_budgets_budget.account_monthly[0].notification :
      n.comparison_operator == "GREATER_THAN" && n.threshold_type == "PERCENTAGE" &&
      toset(n.subscriber_email_addresses) == toset(["human@example.com"]) &&
      n.subscriber_sns_topic_arns == null
    ])
    error_message = "four percentage notifications to exactly the human-supplied address expected"
  }
  assert {
    condition = (
      toset([for n in aws_budgets_budget.account_monthly[0].notification : n.threshold if n.notification_type == "ACTUAL"]) == toset([50, 80, 100]) &&
      [for n in aws_budgets_budget.account_monthly[0].notification : n.threshold if n.notification_type == "FORECASTED"] == [100]
    )
    error_message = "notifications: ACTUAL at 50 / 80 / 100 percent and FORECASTED at 100 percent"
  }
  # A budget alone creates no tier and no schedule.
  assert {
    condition     = length(aws_neptune_cluster.graph) == 0 && length(aws_scheduler_schedule.neptune_stop) == 0 && output.budget_name == "scholarchain-p7-storage-test-account-monthly"
    error_message = "the budget is independent of the tiers"
  }
}

run "rejects_budget_without_address" {
  command = plan

  variables {
    enable_budget    = true
    budget_limit_usd = 25
  }

  expect_failures = [var.budget_notification_email]
}

run "rejects_budget_without_limit" {
  command = plan

  variables {
    enable_budget             = true
    budget_notification_email = "human@example.com"
  }

  expect_failures = [var.budget_limit_usd]
}

run "rejects_budget_address_that_is_not_an_address" {
  command = plan

  variables {
    enable_budget             = true
    budget_limit_usd          = 25
    budget_notification_email = "not-an-address"
  }

  expect_failures = [var.budget_notification_email]
}

run "rejects_budget_values_without_budget" {
  command = plan

  variables {
    budget_limit_usd          = 25
    budget_notification_email = "human@example.com"
  }

  expect_failures = [var.budget_limit_usd, var.budget_notification_email]
}

# ------------------------------------------------------------------ N4: public endpoint engine floor

run "rejects_public_endpoint_below_engine_1_4_6" {
  command = plan

  variables {
    enable_neptune              = true
    neptune_engine_version      = "1.4.5.0"
    neptune_client_access       = "public_endpoint"
    neptune_public_client_cidrs = ["203.0.113.10/32"]
  }

  expect_failures = [var.neptune_client_access]
}

run "rejects_public_endpoint_on_engine_1_3" {
  command = plan

  variables {
    enable_neptune              = true
    neptune_engine_version      = "1.3.9.9"
    neptune_client_access       = "public_endpoint"
    neptune_public_client_cidrs = ["203.0.113.10/32"]
  }

  expect_failures = [var.neptune_client_access]
}

run "public_endpoint_accepts_later_engine_lines" {
  command = plan

  variables {
    enable_neptune              = true
    neptune_engine_version      = "1.5.0.0"
    neptune_client_access       = "public_endpoint"
    neptune_public_client_cidrs = ["203.0.113.10/32"]
  }

  assert {
    condition     = aws_neptune_cluster_instance.graph[0].publicly_accessible == true && aws_neptune_cluster.graph[0].iam_database_authentication_enabled == true
    error_message = "an engine line after 1.4 must be accepted for public_endpoint, with IAM auth on"
  }
}

# The engine floor applies to public_endpoint only: the private modes keep accepting 1.4.5.0.
run "private_modes_have_no_engine_floor" {
  command = plan

  variables {
    enable_neptune         = true
    neptune_engine_version = "1.4.5.0"
    neptune_client_access  = "ssm_port_forward"
  }

  assert {
    condition     = aws_neptune_cluster.graph[0].engine_version == "1.4.5.0" && aws_neptune_cluster_instance.graph[0].publicly_accessible == false
    error_message = "ssm_port_forward must not be tied to the public-endpoint engine floor"
  }
}
