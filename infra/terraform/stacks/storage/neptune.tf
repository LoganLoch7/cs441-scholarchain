# Tier 4 (enable_neptune, default OFF): the smallest Neptune that supports the course gate
# (bulk-loader loads from S3 and read-only parameterised openCypher), in its own isolated VPC.
#
#   VPC (one /24)             no internet gateway, no NAT gateway, no public subnet, no public IP
#   two isolated /26 subnets  two AZs (a Neptune subnet group needs two)
#   S3 GATEWAY endpoint       no hourly charge; lets the Neptune bulk loader read the data bucket.
#                             Its endpoint policy admits ONLY this stack's data bucket.
#   Neptune cluster           IAM database authentication ON, storage encrypted (aws/rds key),
#                             one instance (db.t3.medium by default), NOT publicly accessible
#   bulk-loader service role  assumed by Neptune (rds.amazonaws.com); S3 read on graph/runs/ only
#                             (bulk-load sources are graph/runs/<runId>/...)
#   security groups           `neptune` admits TCP 8182 from the `graph-client` group only;
#                             `graph-client` is attached to nothing by default
#
# What this FILE creates by default (neptune_client_access = "none"): no compute and no network
# path from outside the VPC. Neptune then has no endpoint a developer laptop can reach, and tier 4
# can be CREATED but its integration test cannot be RUN. The client access path is a separate,
# default-OFF choice authored in neptune_access.tf (README.md, "Reaching Neptune"):
#   ssm_port_forward   a small SSM-managed instance + three interface endpoints; the lines above
#                      stay true for Neptune itself (private, no internet gateway, no CIDR rule)
#   public_endpoint    internet gateway + default route + publicly accessible instance + ingress
#                      from the human's /32 only; the "no internet gateway / no public" lines
#                      above then do NOT hold
#
# Bulk-load path (all in this file): the loader principal PUTs Gremlin CSV under
# graph/runs/<runId>/ and calls POST /loader with iamRoleArn = the bulk-loader role below. Neptune
# assumes that role (trust: rds.amazonaws.com; the role is associated with the cluster through
# `iam_roles`) and reads the files through the S3 GATEWAY endpoint, which is attached to the one
# route table both Neptune subnets use. The caller needs neptune-db:StartLoaderJob /
# GetLoaderJobStatus (iam.tf) and no iam:PassRole (ASSUMPTION: the association, not the caller,
# authorises the role; not read from documentation in this round).
#
# Serverless is not used: its minimum capacity is billed per hour at a rate that is not lower than
# one db.t3.medium (ASSUMED list prices; README.md), and it adds a capacity range to review.
#
# Argument names follow the provisional Phase 6 runtime and network stacks; UNVERIFIED in this
# stack until the human's init + validate. Service behaviour (loader role trust conditions, the
# need for the S3 prefix-list egress rule, TLS) is UNVERIFIED until a human plan, apply and test.

locals {
  neptune_count = var.enable_neptune ? 1 : 0

  neptune_subnet_cidrs = [for i in range(2) : cidrsubnet(var.neptune_vpc_cidr, 2, i)]
}

# ---------------------------------------------------------------- network

resource "aws_vpc" "graph" {
  count = local.neptune_count

  cidr_block           = var.neptune_vpc_cidr
  enable_dns_support   = true
  enable_dns_hostnames = true

  tags = { Name = "${local.name_prefix}-graph" }
}

# Lock down the default security group: no rules at all (nothing should use it).
resource "aws_default_security_group" "graph" {
  count = local.neptune_count

  vpc_id = aws_vpc.graph[0].id

  tags = { Name = "${local.name_prefix}-graph-default-unused" }
}

resource "aws_subnet" "graph" {
  count = var.enable_neptune ? 2 : 0

  vpc_id                  = aws_vpc.graph[0].id
  availability_zone       = var.neptune_availability_zones[count.index]
  cidr_block              = local.neptune_subnet_cidrs[count.index]
  map_public_ip_on_launch = false

  tags = {
    Name = "${local.name_prefix}-graph-isolated-${var.neptune_availability_zones[count.index]}"
    Tier = "isolated"
  }
}

# Route table of both Neptune subnets: the implicit local route plus the S3 gateway endpoint
# route. By default no default route, no internet gateway, no NAT. Only the public_endpoint access
# mode adds an internet gateway and a default route (neptune_access.tf).
resource "aws_route_table" "graph" {
  count = local.neptune_count

  vpc_id = aws_vpc.graph[0].id

  tags = { Name = "${local.name_prefix}-graph-isolated" }
}

resource "aws_route_table_association" "graph" {
  count = var.enable_neptune ? 2 : 0

  subnet_id      = aws_subnet.graph[count.index].id
  route_table_id = aws_route_table.graph[0].id
}

resource "aws_vpc_endpoint" "s3" {
  count = local.neptune_count

  vpc_id            = aws_vpc.graph[0].id
  service_name      = "com.amazonaws.${var.region}.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.graph[0].id]

  # Only this stack's data bucket is reachable through the endpoint (read only).
  policy = jsonencode({ Version = "2012-10-17", Statement = local.s3_endpoint_policy_statements })

  tags = { Name = "${local.name_prefix}-graph-s3" }
}

# ---------------------------------------------------------------- security groups
# Terraform removes AWS's default allow-all egress rule from groups it creates, so each group has
# exactly the rules below (plus, per access mode, those in neptune_access.tf). No rule in this
# file names a CIDR; there is no 0.0.0.0/0 in any security-group rule of this stack. The only
# CIDR-based rule is the public_endpoint ingress from the human's /32 (neptune_access.tf).

resource "aws_security_group" "neptune" {
  count = local.neptune_count

  name        = "${local.name_prefix}-neptune"
  description = "ScholarChain Neptune: 8182 from the graph-client group only"
  vpc_id      = aws_vpc.graph[0].id

  tags = { Name = "${local.name_prefix}-neptune" }
}

resource "aws_security_group" "graph_client" {
  count = local.neptune_count

  name        = "${local.name_prefix}-graph-client"
  description = "ScholarChain Neptune test client (attached only to the SSM port-forwarding host, if enabled)"
  vpc_id      = aws_vpc.graph[0].id

  tags = { Name = "${local.name_prefix}-graph-client" }
}

resource "aws_vpc_security_group_ingress_rule" "neptune_from_client" {
  count = local.neptune_count

  security_group_id            = aws_security_group.neptune[0].id
  description                  = "Neptune HTTPS (IAM auth) from the graph-client group"
  ip_protocol                  = "tcp"
  from_port                    = local.neptune_port
  to_port                      = local.neptune_port
  referenced_security_group_id = aws_security_group.graph_client[0].id
}

resource "aws_vpc_security_group_egress_rule" "client_to_neptune" {
  count = local.neptune_count

  security_group_id            = aws_security_group.graph_client[0].id
  description                  = "graph-client to Neptune"
  ip_protocol                  = "tcp"
  from_port                    = local.neptune_port
  to_port                      = local.neptune_port
  referenced_security_group_id = aws_security_group.neptune[0].id
}

# Bulk loader: Neptune reads S3 over HTTPS through the gateway endpoint (the S3 prefix list).
# UNVERIFIED whether Neptune's own S3 traffic is subject to this group; the rule is the narrowest
# form that works if it is.
resource "aws_vpc_security_group_egress_rule" "neptune_to_s3" {
  count = local.neptune_count

  security_group_id = aws_security_group.neptune[0].id
  description       = "Neptune bulk loader to S3 (gateway endpoint prefix list)"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  prefix_list_id    = aws_vpc_endpoint.s3[0].prefix_list_id
}

# ---------------------------------------------------------------- bulk-loader service role
# Assumed by the Neptune service only. This is NOT a principal role for a person or a test.

locals {
  # Trust: the Neptune service only (it uses the RDS service principal). The fact sheet marks the
  # trust-policy details NOT FOUND on the pages read (OPEN FACT, page NI in README.md).
  # Confused-deputy guard: aws:SourceAccount. UNVERIFIED that Neptune sends that key on this
  # call; if the first bulk load fails with an access error on the ROLE, the pre-reviewed
  # fallback is neptune_loader_trust_require_source_account = false (variables.tf).
  neptune_loader_trust_statements = [
    merge(
      {
        Sid       = "NeptuneAssumeRole"
        Effect    = "Allow"
        Principal = { Service = "rds.amazonaws.com" }
        Action    = "sts:AssumeRole"
      },
      var.neptune_loader_trust_require_source_account ? {
        Condition = {
          StringEquals = { "aws:SourceAccount" = var.expected_account_id }
        }
      } : {},
    ),
  ]

  # S3 read scope: the graph area's run directories ONLY (bulk-load sources are
  # s3://<bucket>/graph/runs/<runId>/neptune/csv/...). The `source` of a load request is a key
  # prefix (or one key) under graph/runs/, so the listing Neptune makes for it matches
  # "graph/runs/*". UNVERIFIED whether the loader also makes a bucket-level call (HeadBucket needs
  # an unconditioned s3:ListBucket; GetBucketLocation); the pre-reviewed fallback for that is
  # neptune_loader_bucket_wide_list_fallback = true (variables.tf). Object reads never widen.
  neptune_loader_s3_statements = concat(
    [
      {
        Sid      = "ReadGraphLoadFiles"
        Effect   = "Allow"
        Action   = ["s3:GetObject"]
        Resource = ["${local.bucket_arn}/${local.s3_prefixes.graph}${local.s3_run_segment}*"]
      },
      {
        Sid       = "ListGraphPrefix"
        Effect    = "Allow"
        Action    = ["s3:ListBucket"]
        Resource  = [local.bucket_arn]
        Condition = { StringLike = { "s3:prefix" = ["${local.s3_prefixes.graph}${local.s3_run_segment}*"] } }
      },
    ],
    [
      for s in [
        {
          Sid      = "BucketLevelReadFallback"
          Effect   = "Allow"
          Action   = ["s3:ListBucket", "s3:GetBucketLocation"]
          Resource = [local.bucket_arn]
        },
      ] : s if var.neptune_loader_bucket_wide_list_fallback
    ],
  )

  # S3 gateway endpoint policy: read-only, this stack's data bucket only. It is an upper bound for
  # everything in the VPC (the IAM policies above decide which keys a principal may read).
  s3_endpoint_policy_statements = [
    {
      Sid       = "DataBucketReadOnly"
      Effect    = "Allow"
      Principal = "*"
      Action = concat(
        ["s3:GetObject", "s3:ListBucket"],
        var.neptune_loader_bucket_wide_list_fallback ? ["s3:GetBucketLocation"] : [],
      )
      Resource = [local.bucket_arn, "${local.bucket_arn}/*"]
    },
  ]
}

resource "aws_iam_role" "neptune_loader" {
  count = local.neptune_count

  name                 = "${local.name_prefix}-neptune-loader"
  description          = "ScholarChain ${var.environment} Neptune bulk-loader service role (S3 read on graph/ only)"
  assume_role_policy   = jsonencode({ Version = "2012-10-17", Statement = local.neptune_loader_trust_statements })
  max_session_duration = 3600
}

resource "aws_iam_role_policy" "neptune_loader_s3" {
  count = local.neptune_count

  name   = "${local.name_prefix}-neptune-loader-s3"
  role   = aws_iam_role.neptune_loader[0].id
  policy = jsonencode({ Version = "2012-10-17", Statement = local.neptune_loader_s3_statements })
}

# ---------------------------------------------------------------- cluster

resource "aws_neptune_subnet_group" "graph" {
  count = local.neptune_count

  name        = local.name_prefix
  description = "ScholarChain Neptune: isolated subnets (no internet route)"
  subnet_ids  = aws_subnet.graph[*].id
}

resource "aws_neptune_cluster" "graph" {
  count = local.neptune_count

  cluster_identifier                  = local.name_prefix
  engine                              = "neptune"
  engine_version                      = var.neptune_engine_version
  port                                = local.neptune_port
  neptune_subnet_group_name           = aws_neptune_subnet_group.graph[0].name
  vpc_security_group_ids              = [aws_security_group.neptune[0].id]
  iam_database_authentication_enabled = true
  iam_roles                           = [aws_iam_role.neptune_loader[0].arn]
  storage_encrypted                   = true # AWS managed key aws/rds
  backup_retention_period             = 1    # the minimum; automated backups go with the cluster
  deletion_protection                 = !var.allow_destroy
  skip_final_snapshot                 = var.neptune_skip_final_snapshot
  final_snapshot_identifier           = var.neptune_skip_final_snapshot ? null : "${local.name_prefix}-final"
  copy_tags_to_snapshot               = true
  apply_immediately                   = true
  allow_major_version_upgrade         = false

  # The loader role's S3 policy must exist before a load can succeed; ordering only.
  depends_on = [aws_iam_role_policy.neptune_loader_s3, aws_route_table_association.graph]
}

resource "aws_neptune_cluster_instance" "graph" {
  count = local.neptune_count

  identifier                 = "${local.name_prefix}-1"
  cluster_identifier         = aws_neptune_cluster.graph[0].id
  engine                     = "neptune"
  instance_class             = var.neptune_instance_class
  neptune_subnet_group_name  = aws_neptune_subnet_group.graph[0].name
  publicly_accessible        = local.neptune_public # false unless neptune_client_access = "public_endpoint"
  auto_minor_version_upgrade = false
  apply_immediately          = true

  # public_endpoint mode only (empty otherwise): the internet route must exist first. Ordering only.
  depends_on = [aws_route.graph_default]
}
