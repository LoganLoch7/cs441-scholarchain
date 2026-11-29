# Tier 2: six DynamoDB tables, on-demand billing (no idle capacity charge).
#
# Key design comes entirely from var.dynamodb_tables (variables.tf), which mirrors the final
# storage layout (DynamoLayout.scala, 2026-11-28): string pk / sk on all six; one GSI,
# bySucceededContent on runLedger (partition key succeededContentKey, projection ALL); TTL
# attribute expiresAtEpochSeconds on entityLinkCache and querySessions only.
#
# Encryption at rest: KMS-backed AWS managed key aws/dynamodb (server_side_encryption enabled).
# No customer-managed key: no principal needs kms:* permissions.
#
# Protection settings for a bounded test environment:
#   deletion protection  ON by default (!allow_destroy): free, and it stops an accidental or
#                        untargeted destroy; teardown turns it off deliberately (README.md).
#   point-in-time recovery OFF by default: the items are synthetic and re-creatable by the test,
#                        so continuous backups protect nothing of value here. Turn it on with
#                        dynamodb_point_in_time_recovery = true before any non-synthetic load.

resource "aws_dynamodb_table" "state" {
  for_each = { for key, t in local.dynamodb_tables : key => t if var.enable_dynamodb }

  name                        = each.value.name
  billing_mode                = "PAY_PER_REQUEST"
  hash_key                    = each.value.hash_key
  range_key                   = each.value.range_key
  deletion_protection_enabled = !var.allow_destroy

  dynamic "attribute" {
    for_each = each.value.key_attributes
    content {
      name = attribute.key
      type = attribute.value
    }
  }

  dynamic "global_secondary_index" {
    for_each = { for g in each.value.gsis : g.name => g }
    content {
      name            = global_secondary_index.value.name
      projection_type = global_secondary_index.value.projection_type

      # key_schema is accepted by hashicorp/aws 6.74.0 (`terraform validate`, 2026-11-28).
      key_schema {
        attribute_name = global_secondary_index.value.hash_key
        key_type       = "HASH"
      }

      dynamic "key_schema" {
        for_each = global_secondary_index.value.range_key == null ? [] : [global_secondary_index.value.range_key]
        content {
          attribute_name = key_schema.value
          key_type       = "RANGE"
        }
      }
    }
  }

  # TTL only where the table declares a TTL attribute (genuinely disposable data).
  dynamic "ttl" {
    for_each = each.value.ttl_attribute == null ? [] : [each.value.ttl_attribute]
    content {
      attribute_name = ttl.value
      enabled        = true
    }
  }

  server_side_encryption {
    enabled = true # AWS managed key aws/dynamodb
  }

  point_in_time_recovery {
    enabled = var.dynamodb_point_in_time_recovery
  }
}
