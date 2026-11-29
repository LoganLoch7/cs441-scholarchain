# Tier 4 client access path (neptune_client_access, default "none" = nothing in this file exists).
# Security-relevant and cost-bearing: each mode is a separate human decision (README.md,
# "Reaching Neptune"). IAM database authentication stays ON in every mode: every request to the
# cluster must be SigV4-signed for the service `neptune-db`, whatever the network path.
#
# ---- "ssm_port_forward" (RECOMMENDED; Neptune itself stays private)
#   one small EC2 instance   Amazon Linux 2023, in the first isolated subnet, NO public IP, NO key
#                            pair, NO inbound rule, IMDSv2 only, encrypted root volume. It runs
#                            nothing but the SSM agent that the image ships.
#   instance role + profile  the AWS managed policy AmazonSSMManagedInstanceCore only
#   three INTERFACE endpoints ssm, ssmmessages, ec2messages in the same single subnet (one network
#                            interface each), because the VPC has no route to the internet
#   two security groups      ssm-host: egress 443 to the endpoints group only;
#                            ssm-endpoints: ingress 443 from ssm-host only.
#                            The instance also carries `graph-client` (egress 8182 to Neptune).
#   The human opens a Session Manager port-forwarding session (document
#   AWS-StartPortForwardingSessionToRemoteHost) from their own terminal with their own
#   credentials; the test connects to 127.0.0.1:8182. No inbound port is open anywhere.
#
# ---- "public_endpoint" (cheapest; depends on OPEN FACTS, README.md)
#   internet gateway + default route in the Neptune route table (the subnets become public)
#   publicly_accessible = true on the Neptune instance (neptune.tf)
#   ingress TCP 8182 on the Neptune group from neptune_public_client_cidrs (/32 only, required,
#   no default). No compute, no interface endpoint.
#   NOT CONFIRMED offline: that Neptune supports a public endpoint for the chosen engine version
#   and instance class, and its exact prerequisites. `terraform validate` only shows that the
#   provider accepts the argument.
#
# UNVERIFIED until a human plan / apply: every argument's service-side effect; that the Amazon
# Linux 2023 image registers with Systems Manager through the three endpoints alone; that
# `publicly_accessible` can be changed in place (a change of access mode may REPLACE the instance).

locals {
  neptune_ssm    = var.enable_neptune && var.neptune_client_access == "ssm_port_forward"
  neptune_public = var.enable_neptune && var.neptune_client_access == "public_endpoint"

  neptune_ssm_count    = local.neptune_ssm ? 1 : 0
  neptune_public_count = local.neptune_public ? 1 : 0

  ssm_endpoint_services = ["ssm", "ssmmessages", "ec2messages"]

  # t4g = Graviton (arm64); t3 = x86_64. Public Systems Manager parameter published by AWS with
  # the current Amazon Linux 2023 image id (not a secret).
  ssm_host_arch          = startswith(var.neptune_ssm_instance_type, "t4g.") ? "arm64" : "x86_64"
  ssm_host_ami_parameter = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-${local.ssm_host_arch}"

  ssm_host_trust_statements = [
    {
      Sid       = "Ec2AssumeRole"
      Effect    = "Allow"
      Principal = { Service = "ec2.amazonaws.com" }
      Action    = "sts:AssumeRole"
    },
  ]
  ssm_host_managed_policy_arn = "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore"
}

# ================================================================ ssm_port_forward

data "aws_ssm_parameter" "ssm_host_ami" {
  count = local.neptune_ssm_count

  name = local.ssm_host_ami_parameter
}

resource "aws_security_group" "ssm_host" {
  count = local.neptune_ssm_count

  name        = "${local.name_prefix}-ssm-host"
  description = "ScholarChain port-forwarding host: no ingress; egress 443 to the SSM endpoints only"
  vpc_id      = aws_vpc.graph[0].id

  tags = { Name = "${local.name_prefix}-ssm-host" }
}

resource "aws_security_group" "ssm_endpoints" {
  count = local.neptune_ssm_count

  name        = "${local.name_prefix}-ssm-endpoints"
  description = "ScholarChain SSM interface endpoints: 443 from the port-forwarding host only"
  vpc_id      = aws_vpc.graph[0].id

  tags = { Name = "${local.name_prefix}-ssm-endpoints" }
}

resource "aws_vpc_security_group_egress_rule" "ssm_host_to_endpoints" {
  count = local.neptune_ssm_count

  security_group_id            = aws_security_group.ssm_host[0].id
  description                  = "SSM agent to the interface endpoints"
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  referenced_security_group_id = aws_security_group.ssm_endpoints[0].id
}

resource "aws_vpc_security_group_ingress_rule" "ssm_endpoints_from_host" {
  count = local.neptune_ssm_count

  security_group_id            = aws_security_group.ssm_endpoints[0].id
  description                  = "HTTPS from the port-forwarding host"
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  referenced_security_group_id = aws_security_group.ssm_host[0].id
}

# One network interface per endpoint: a single subnet (the instance's), not both.
resource "aws_vpc_endpoint" "ssm" {
  for_each = local.neptune_ssm ? toset(local.ssm_endpoint_services) : toset([])

  vpc_id              = aws_vpc.graph[0].id
  service_name        = "com.amazonaws.${var.region}.${each.key}"
  vpc_endpoint_type   = "Interface"
  subnet_ids          = [aws_subnet.graph[0].id]
  security_group_ids  = [aws_security_group.ssm_endpoints[0].id]
  private_dns_enabled = true

  tags = { Name = "${local.name_prefix}-${each.key}" }
}

resource "aws_iam_role" "ssm_host" {
  count = local.neptune_ssm_count

  name                 = "${local.name_prefix}-ssm-host"
  description          = "ScholarChain ${var.environment} port-forwarding host (Systems Manager core only; no data access)"
  assume_role_policy   = jsonencode({ Version = "2012-10-17", Statement = local.ssm_host_trust_statements })
  max_session_duration = 3600
}

# The instance role has NO access to any ScholarChain store: no S3, DynamoDB, S3 Vectors or
# neptune-db permission. A tunnelled request is authorised by the CLIENT's own SigV4 credentials.
resource "aws_iam_role_policy_attachment" "ssm_host_core" {
  count = local.neptune_ssm_count

  role       = aws_iam_role.ssm_host[0].name
  policy_arn = local.ssm_host_managed_policy_arn
}

resource "aws_iam_instance_profile" "ssm_host" {
  count = local.neptune_ssm_count

  name = "${local.name_prefix}-ssm-host"
  role = aws_iam_role.ssm_host[0].name
}

resource "aws_instance" "ssm_host" {
  count = local.neptune_ssm_count

  ami                         = data.aws_ssm_parameter.ssm_host_ami[0].insecure_value
  instance_type               = var.neptune_ssm_instance_type
  subnet_id                   = aws_subnet.graph[0].id
  associate_public_ip_address = false
  iam_instance_profile        = aws_iam_instance_profile.ssm_host[0].name
  monitoring                  = false # no detailed-monitoring charge
  # No key_name: there is no SSH access and no key pair. No user_data: nothing is installed.

  vpc_security_group_ids = [
    aws_security_group.ssm_host[0].id,
    aws_security_group.graph_client[0].id,
  ]

  metadata_options {
    http_endpoint               = "enabled"
    http_tokens                 = "required" # IMDSv2 only
    http_put_response_hop_limit = 1
  }

  root_block_device {
    encrypted             = true # AWS managed key aws/ebs
    volume_type           = "gp3"
    delete_on_termination = true

    tags = merge(local.common_tags, { Name = "${local.name_prefix}-ssm-host" })
  }

  tags = { Name = "${local.name_prefix}-ssm-host" }

  lifecycle {
    # The public parameter moves to each new image; do not replace a running host for that.
    ignore_changes = [ami]
  }

  # The agent registers at first boot: the endpoints, their rules and the role policy must exist.
  depends_on = [
    aws_vpc_endpoint.ssm,
    aws_vpc_security_group_egress_rule.ssm_host_to_endpoints,
    aws_vpc_security_group_ingress_rule.ssm_endpoints_from_host,
    aws_iam_role_policy_attachment.ssm_host_core,
  ]
}

# ================================================================ public_endpoint

resource "aws_internet_gateway" "graph" {
  count = local.neptune_public_count

  vpc_id = aws_vpc.graph[0].id

  tags = { Name = "${local.name_prefix}-graph" }
}

# The default ROUTE names 0.0.0.0/0 (a route, not a security-group rule): return traffic to the
# client. Who may connect is decided by the /32 ingress rule below and by IAM authentication.
resource "aws_route" "graph_default" {
  count = local.neptune_public_count

  route_table_id         = aws_route_table.graph[0].id
  destination_cidr_block = "0.0.0.0/0"
  gateway_id             = aws_internet_gateway.graph[0].id
}

resource "aws_vpc_security_group_ingress_rule" "neptune_from_public_client" {
  for_each = toset(local.neptune_public ? var.neptune_public_client_cidrs : [])

  security_group_id = aws_security_group.neptune[0].id
  description       = "Neptune HTTPS (IAM auth) from one human-supplied client address"
  ip_protocol       = "tcp"
  from_port         = local.neptune_port
  to_port           = local.neptune_port
  cidr_ipv4         = each.value
}
