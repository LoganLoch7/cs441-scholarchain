# Outputs: exactly the NON-SECRET values the storage configuration needs. No output is sensitive;
# none contains a credential. Disabled tiers give empty maps / null.

output "environment" {
  description = "Planning environment name."
  value       = var.environment
}

output "region" {
  description = "AWS region of every store."
  value       = var.region
}

# ---------------------------------------------------------------- S3

output "data_bucket_name" {
  description = "Versioned data bucket (raw/, curated/, graph/, semantic-context/, reports/, logs/)."
  value       = aws_s3_bucket.data.bucket
}

output "data_bucket_prefixes" {
  description = "Logical name => key prefix (each ends in '/')."
  value       = local.s3_prefixes
}

# ---------------------------------------------------------------- DynamoDB

output "dynamodb_table_names" {
  description = "Storage configuration key => DynamoDB table name (empty when tier 2 is off)."
  value       = { for key, t in aws_dynamodb_table.state : key => t.name }
}

output "dynamodb_table_arns" {
  description = "Storage configuration key => table ARN (empty when tier 2 is off)."
  value       = { for key, t in aws_dynamodb_table.state : key => t.arn }
}

output "dynamodb_ttl_attributes" {
  description = "Storage configuration key => TTL attribute, only for tables whose TTL is on (empty when tier 2 is off)."
  value       = var.enable_dynamodb ? local.dynamodb_ttl_attributes : {}
}

# ---------------------------------------------------------------- S3 Vectors

output "vector_bucket_name" {
  description = "S3 Vectors bucket name (null when tier 3 is off)."
  value       = one(aws_s3vectors_vector_bucket.vectors[*].vector_bucket_name)
}

output "vector_index_names" {
  description = "The S3 Vectors index names that exist (empty when tier 3 is off)."
  value       = sort(keys(aws_s3vectors_index.index))
}

output "vector_index_arns" {
  description = "Index name => index ARN (empty when tier 3 is off)."
  value       = { for name, i in aws_s3vectors_index.index : name => i.index_arn }
}

output "vector_index_settings" {
  description = "Index name => dimension, distance metric and data type as created (empty when tier 3 is off)."
  value = {
    for name, i in aws_s3vectors_index.index : name => {
      dimension       = i.dimension
      distance_metric = i.distance_metric
      data_type       = i.data_type
    }
  }
}

# ---------------------------------------------------------------- Neptune

output "neptune_endpoint" {
  description = "Neptune cluster (writer) endpoint host name; reachable only as neptune_client_access allows (null when tier 4 is off)."
  value       = one(aws_neptune_cluster.graph[*].endpoint)
}

output "neptune_reader_endpoint" {
  description = "Neptune reader endpoint host name (null when tier 4 is off)."
  value       = one(aws_neptune_cluster.graph[*].reader_endpoint)
}

output "neptune_port" {
  description = "Neptune port (null when tier 4 is off)."
  value       = var.enable_neptune ? local.neptune_port : null
}

output "neptune_cluster_resource_id" {
  description = "Neptune cluster resource id used in neptune-db ARNs (null when tier 4 is off)."
  value       = one(aws_neptune_cluster.graph[*].cluster_resource_id)
}

output "neptune_loader_role_arn" {
  description = "IAM role the bulk loader request names as iamRoleArn (null when tier 4 is off)."
  value       = one(aws_iam_role.neptune_loader[*].arn)
}

output "neptune_vpc_id" {
  description = "Isolated Neptune VPC (null when tier 4 is off)."
  value       = one(aws_vpc.graph[*].id)
}

output "neptune_subnet_ids" {
  description = "Isolated subnets a test client must run in (empty when tier 4 is off)."
  value       = aws_subnet.graph[*].id
}

output "neptune_client_security_group_id" {
  description = "Security group a test client must carry to reach Neptune on 8182 (null when tier 4 is off)."
  value       = one(aws_security_group.graph_client[*].id)
}

# ---------------------------------------------------------------- IAM

output "loader_policy_arn" {
  description = "Customer-managed policy for the loader / integration-test principal."
  value       = aws_iam_policy.loader.arn
}

output "runtime_read_policy_arn" {
  description = "Customer-managed READ-ONLY policy for runtime principals."
  value       = aws_iam_policy.runtime_read.arn
}

output "runtime_state_write_policy_arn" {
  description = "Policy granting PutItem on querySessions and entityLinkCache only; not attached by default (null when tier 2 is off)."
  value       = one(aws_iam_policy.runtime_state_write[*].arn)
}

# ---------------------------------------------------------------- Neptune client access path

output "neptune_client_access" {
  description = "The client access path in effect: none | ssm_port_forward | public_endpoint (null when tier 4 is off)."
  value       = var.enable_neptune ? var.neptune_client_access : null
}

output "neptune_bulk_load_s3_prefix" {
  description = "Value of the storage configuration key neptune.bulkLoadS3Prefix: s3://<data bucket>/<graph prefix> (null when tier 4 is off)."
  value       = var.enable_neptune ? "s3://${aws_s3_bucket.data.bucket}/${local.s3_prefixes.graph}" : null
}

# The values a HUMAN needs to open the Session Manager port-forwarding session from their own
# terminal with their own credentials (README.md, "Reaching Neptune"). No secret.
output "neptune_ssm_port_forward" {
  description = "Session Manager port-forwarding parameters: target instance, session document, remote host and ports (null unless neptune_client_access = ssm_port_forward)."
  value = local.neptune_ssm ? {
    region            = var.region
    target            = aws_instance.ssm_host[0].id
    document_name     = "AWS-StartPortForwardingSessionToRemoteHost"
    host              = aws_neptune_cluster.graph[0].endpoint
    port_number       = tostring(local.neptune_port)
    local_port_number = tostring(local.neptune_port)
  } : null
}

# ---------------------------------------------------------------- test roles

output "test_loader_role_arn" {
  description = "ARN of the bounded-test LOADER role (null unless enable_test_roles). Not a credential."
  value       = one(aws_iam_role.test_loader[*].arn)
}

output "test_runtime_read_role_arn" {
  description = "ARN of the bounded-test READ-ONLY role (null unless enable_test_roles). Not a credential."
  value       = one(aws_iam_role.test_runtime_read[*].arn)
}

# ---------------------------------------------------------------- one object for the live config

# Everything the storage live configuration file needs (modules/storage/LIVE-INTEGRATION.md,
# "Configuration keys"), under the configuration key names. Derived from the resources above; no
# credential, no secret. Disabled tiers give null / empty values.
output "storage_live_config" {
  description = "Non-secret values for the storage live configuration, keyed like the ScholarChain configuration (application.region, storage.layout, dynamoTables, s3Vectors, neptune)."
  value = {
    application = { region = var.region }
    storage = {
      layout = {
        raw             = { bucket = aws_s3_bucket.data.bucket, prefix = local.s3_prefixes.raw }
        curated         = { bucket = aws_s3_bucket.data.bucket, prefix = local.s3_prefixes.curated }
        graph           = { bucket = aws_s3_bucket.data.bucket, prefix = local.s3_prefixes.graph }
        semanticContext = { bucket = aws_s3_bucket.data.bucket, prefix = local.s3_prefixes.semantic_context }
        reports         = { bucket = aws_s3_bucket.data.bucket, prefix = local.s3_prefixes.reports }
        logs            = { bucket = aws_s3_bucket.data.bucket, prefix = local.s3_prefixes.logs }
      }
    }
    dynamoTables = { for key, t in aws_dynamodb_table.state : key => t.name }
    s3Vectors = {
      vectorBucket    = one(aws_s3vectors_vector_bucket.vectors[*].vector_bucket_name)
      vectorBucketArn = var.enable_s3_vectors ? local.vector_bucket_arn : null
      indexNames      = sort(keys(aws_s3vectors_index.index))
      indexArns       = { for name, i in aws_s3vectors_index.index : name => i.index_arn }
      indexSettings = {
        for name, i in aws_s3vectors_index.index : name => {
          dimension      = i.dimension
          distanceMetric = i.distance_metric
          dataType       = i.data_type
        }
      }
    }
    neptune = {
      endpoint         = one(aws_neptune_cluster.graph[*].endpoint)
      port             = var.enable_neptune ? local.neptune_port : null
      iamAuth          = var.enable_neptune ? true : null
      loaderRoleArn    = one(aws_iam_role.neptune_loader[*].arn)
      bulkLoadS3Prefix = var.enable_neptune ? "s3://${aws_s3_bucket.data.bucket}/${local.s3_prefixes.graph}" : null
      clientAccess     = var.enable_neptune ? var.neptune_client_access : null
    }
  }
}

# ---------------------------------------------------------------- runtime controls

output "neptune_stop_deadline_utc" {
  description = "UTC instant of the one-time unattended STOP of the Neptune cluster and the port-forwarding host (null when tier 4 is off)."
  value       = var.enable_neptune ? var.neptune_stop_deadline_utc : null
}

output "deadline_stop_schedule_names" {
  description = "Names of the one-time EventBridge Scheduler schedules in the default group (empty when tier 4 is off)."
  value       = concat(aws_scheduler_schedule.neptune_stop[*].name, aws_scheduler_schedule.ssm_host_stop[*].name)
}

output "budget_name" {
  description = "Name of the account-wide monthly budget (null unless enable_budget). A notification, not enforcement."
  value       = one(aws_budgets_budget.account_monthly[*].name)
}

output "test_role_max_session_seconds" {
  description = "Maximum session duration of the two test roles (null unless enable_test_roles)."
  value       = var.enable_test_roles ? var.test_role_max_session_seconds : null
}

output "dynamodb_gsi_names" {
  description = "Storage configuration key => GSI names, only for tables that have one (empty when tier 2 is off)."
  value       = { for key, t in local.dynamodb_tables : key => [for g in t.gsis : g.name] if var.enable_dynamodb && length(t.gsis) > 0 }
}
