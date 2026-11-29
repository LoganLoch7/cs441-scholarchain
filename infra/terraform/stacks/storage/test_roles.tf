# Optional TEST principals (enable_test_roles, default OFF). Security-relevant: code-reviewer
# review and human approval of the plan.
#
#   <prefix>-test-loader         carries ONLY the loader policy        (iam.tf)
#   <prefix>-test-runtime-read   carries ONLY the runtime-read policy  (iam.tf)
#
# Both roles:
#   - are assumable ONLY by the single IAM principal the human names in
#     test_role_trusted_principal_arn (an IAM role or user ARN of THIS account; no default, no
#     account root, no wildcard, no service, no federation);
#   - have a short maximum session: test_role_max_session_seconds, default 3600 s (the shortest
#     IAM allows), never more than 14400 s (4 h) without a reviewed change of the variable;
#   - have no inline policy, no permissions boundary change, no instance profile, and no other
#     managed policy. The policies are the SAME objects the offline tests assert on, so the test
#     roles cannot drift from the reviewed action lists.
#
# No IAM user, no access key and no secret is created. Credentials for these roles exist only as
# short-lived STS session credentials that the HUMAN obtains in their own terminal (README.md,
# "Test roles and credential handoff"). Nothing here outputs or stores a credential.
#
# The separate attachment variables (loader_policy_role_names, ...) for EXISTING human-managed
# roles stay available; the two mechanisms are independent.

locals {
  test_role_count = var.enable_test_roles ? 1 : 0

  test_role_trust_statements = [
    {
      Sid       = "HumanSuppliedPrincipalOnly"
      Effect    = "Allow"
      Principal = { AWS = var.test_role_trusted_principal_arn }
      Action    = "sts:AssumeRole"
    },
  ]

  # Maximum session length of both roles: a validated variable (3600 s default = IAM's minimum;
  # at most 14400 s here). A session longer than one hour can only be obtained by a NON-chained
  # caller (README.md, "Credential lifetime").
  test_role_max_session_seconds = var.test_role_max_session_seconds
}

resource "aws_iam_role" "test_loader" {
  count = local.test_role_count

  name                 = "${local.name_prefix}-test-loader"
  description          = "ScholarChain ${var.environment}: bounded-test LOADER principal (loader policy only; 1 h sessions)"
  assume_role_policy   = jsonencode({ Version = "2012-10-17", Statement = local.test_role_trust_statements })
  max_session_duration = local.test_role_max_session_seconds
}

resource "aws_iam_role_policy_attachment" "test_loader" {
  count = local.test_role_count

  role       = aws_iam_role.test_loader[0].name
  policy_arn = aws_iam_policy.loader.arn
}

resource "aws_iam_role" "test_runtime_read" {
  count = local.test_role_count

  name                 = "${local.name_prefix}-test-runtime-read"
  description          = "ScholarChain ${var.environment}: bounded-test READ-ONLY principal (runtime-read policy only; 1 h sessions)"
  assume_role_policy   = jsonencode({ Version = "2012-10-17", Statement = local.test_role_trust_statements })
  max_session_duration = local.test_role_max_session_seconds
}

resource "aws_iam_role_policy_attachment" "test_runtime_read" {
  count = local.test_role_count

  role       = aws_iam_role.test_runtime_read[0].name
  policy_arn = aws_iam_policy.runtime_read.arn
}
