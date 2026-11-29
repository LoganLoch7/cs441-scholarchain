# Runtime controls that act WITHOUT a person watching (fix round after the closure review,
# 2026-11-28). Cost- and security-relevant: code-reviewer review and human approval of the plan.
# Authored offline; nothing here has been planned or applied.
#
# ---- A. Deadline stop (exists exactly when enable_neptune = true)
#   neptune_stop_deadline_utc   REQUIRED with Tier 4 (no default). One UTC instant.
#   One-time EventBridge Scheduler schedules, `at(<deadline>)`, time zone UTC:
#     <prefix>-neptune-stop    calls StopDBCluster on this stack's cluster
#     <prefix>-ssm-host-stop   calls StopInstances on the port-forwarding host (ssm mode only)
#   Scheduler role <prefix>-deadline-stop: trusted by scheduler.amazonaws.com for this account
#   only; may call rds:StopDBCluster on THIS cluster and ec2:StopInstances on THIS instance.
#   Nothing else: no start, no delete, no modify, no data access.
#
#   What it DOES: at the deadline, asks AWS once (plus a few retries within one hour) to STOP the
#   two hourly compute items. Stop is non-destructive: no data, no resource and no Terraform
#   state is removed.
#   What it does NOT guarantee (README.md, "Runtime controls"):
#     - it is not a teardown: a stopped cluster still bills storage, a stopped instance still
#       bills its volume, and the three interface endpoints keep billing by the hour;
#     - a stopped cluster is started again by AWS after seven days (documented; fact sheet
#       round 2), so the teardown must follow within that time;
#     - the stop can FAIL (cluster not in a stoppable state, a wrong target form, the role not
#       yet usable). There is no dead-letter queue and no alarm here: a failure is silent. The
#       human still checks the state after the deadline;
#     - it fires once. Moving the deadline is a reviewed plan + apply. A deadline that is already
#       in the past when applied is NOT assumed to fire (OPEN FACT).
#
#   STATUS: a BACKSTOP, NOT A GUARANTEE. The deadline stop is UNVERIFIED until the human sees the
#   schedules accepted at apply and, ideally, fired once (README.md, "After the Tier 4 apply:
#   verify the deadline stop").
#   DOCUMENTED (fact sheet round 3): the universal-target ARN form
#   `arn:aws:scheduler:::aws-sdk:{{service}}:{{apiAction}}`; the Input shape is "determined by
#   the service API your schedule invokes"; the IAM action rds:StopDBCluster (Neptune management
#   actions use the rds: prefix); a stopped cluster bills storage and backups only and is
#   started again by AWS after seven days.
#   NOT FOUND in documentation (OPEN FACTS F11, F12): the SDK service identifier for Neptune
#   (`neptune` is used below; `rds` is the other candidate) and for EC2; the Input key spelling
#   (`DbClusterIdentifier` is sent below; the API parameter is written `DBClusterIdentifier`);
#   what an at() time in the past does; ActionAfterCompletion; the resource ARN form the action
#   is checked against; whether a db.t3 / db.t4g cluster can be stopped.
#   `terraform validate` proves only that the provider accepts the arguments.
#
# ---- B. Budget notification (enable_budget, default OFF; independent of the tiers)
#   One AWS Budgets monthly COST budget for the WHOLE ACCOUNT (no filter) with e-mail
#   notifications. It is a NOTIFICATION, not enforcement: it stops nothing, and budget data lags
#   behind real usage (hours to a day or more; OPEN FACT for the exact refresh interval).
#   Account-wide on purpose: a tag filter only sees tags that were activated as cost-allocation
#   tags in the billing console (a human, account-level action outside Terraform), and an
#   inactive tag would make the budget silently see nothing.

locals {
  deadline_stop_count          = var.enable_neptune ? 1 : 0
  deadline_stop_ssm_host_count = local.neptune_ssm ? 1 : 0

  deadline_schedule_expression = var.neptune_stop_deadline_utc == null ? null : "at(${var.neptune_stop_deadline_utc})"

  # The cluster identifier is this stack's name prefix (neptune.tf), so the ARN is known at plan.
  neptune_cluster_rds_arn = "arn:aws:rds:${var.region}:${var.expected_account_id}:cluster:${local.name_prefix}"

  deadline_stop_trust_statements = [
    {
      Sid       = "SchedulerAssumeRole"
      Effect    = "Allow"
      Principal = { Service = "scheduler.amazonaws.com" }
      Action    = "sts:AssumeRole"
      Condition = {
        StringEquals = { "aws:SourceAccount" = var.expected_account_id }
      }
    },
  ]

  deadline_stop_statements = concat(
    [
      {
        Sid      = "StopThisNeptuneCluster"
        Effect   = "Allow"
        Action   = ["rds:StopDBCluster"]
        Resource = [local.neptune_cluster_rds_arn]
      },
    ],
    [
      for s in [
        {
          Sid      = "StopThisPortForwardingHost"
          Effect   = "Allow"
          Action   = ["ec2:StopInstances"]
          Resource = [for i in aws_instance.ssm_host : i.arn]
        },
      ] : s if local.neptune_ssm
    ],
  )

  deadline_stop_actions = distinct(flatten([for s in local.deadline_stop_statements : s.Action]))

  # A few retries inside one hour, then give up (the default would retry for a day).
  deadline_stop_retry_attempts  = 5
  deadline_stop_max_age_seconds = 3600

  budget_count = var.enable_budget ? 1 : 0

  # Percent of the limit. ACTUAL at 50 / 80 / 100, and FORECASTED at 100.
  budget_actual_thresholds = [50, 80, 100]
}

# ================================================================ A. deadline stop

resource "aws_iam_role" "deadline_stop" {
  count = local.deadline_stop_count

  name                 = "${local.name_prefix}-deadline-stop"
  description          = "ScholarChain ${var.environment}: EventBridge Scheduler role that may only STOP this stack's Neptune cluster and port-forwarding host"
  assume_role_policy   = jsonencode({ Version = "2012-10-17", Statement = local.deadline_stop_trust_statements })
  max_session_duration = 3600
}

resource "aws_iam_role_policy" "deadline_stop" {
  count = local.deadline_stop_count

  name   = "${local.name_prefix}-deadline-stop"
  role   = aws_iam_role.deadline_stop[0].id
  policy = jsonencode({ Version = "2012-10-17", Statement = local.deadline_stop_statements })

  lifecycle {
    precondition {
      condition     = alltrue([for a in local.deadline_stop_actions : contains(["rds:StopDBCluster", "ec2:StopInstances"], a)])
      error_message = "The deadline-stop role may carry only rds:StopDBCluster and ec2:StopInstances."
    }
  }
}

resource "aws_scheduler_schedule" "neptune_stop" {
  count = local.deadline_stop_count

  name        = "${local.name_prefix}-neptune-stop"
  description = "One-time STOP of the ScholarChain ${var.environment} Neptune cluster at the human-set deadline (non-destructive)"
  group_name  = "default"
  state       = "ENABLED"

  schedule_expression          = local.deadline_schedule_expression
  schedule_expression_timezone = "UTC"
  action_after_completion      = "NONE" # keep the schedule visible after it ran

  flexible_time_window {
    mode = "OFF"
  }

  # UNVERIFIED (F11): the service identifier `neptune` and the Input key `DbClusterIdentifier`
  # are not confirmed by documentation. Read the schedule back after apply (README.md).
  target {
    arn      = "arn:aws:scheduler:::aws-sdk:neptune:stopDBCluster"
    role_arn = aws_iam_role.deadline_stop[0].arn
    input    = jsonencode({ DbClusterIdentifier = aws_neptune_cluster.graph[0].cluster_identifier })

    retry_policy {
      maximum_retry_attempts       = local.deadline_stop_retry_attempts
      maximum_event_age_in_seconds = local.deadline_stop_max_age_seconds
    }
  }

  # The role must be able to act before the schedule can fire. Ordering only.
  depends_on = [aws_iam_role_policy.deadline_stop, aws_neptune_cluster_instance.graph]
}

resource "aws_scheduler_schedule" "ssm_host_stop" {
  count = local.deadline_stop_ssm_host_count

  name        = "${local.name_prefix}-ssm-host-stop"
  description = "One-time STOP of the ScholarChain ${var.environment} port-forwarding host at the human-set deadline (non-destructive)"
  group_name  = "default"
  state       = "ENABLED"

  schedule_expression          = local.deadline_schedule_expression
  schedule_expression_timezone = "UTC"
  action_after_completion      = "NONE"

  flexible_time_window {
    mode = "OFF"
  }

  # UNVERIFIED (F11): the service identifier `ec2` and the Input key `InstanceIds`.
  target {
    arn      = "arn:aws:scheduler:::aws-sdk:ec2:stopInstances"
    role_arn = aws_iam_role.deadline_stop[0].arn
    input    = jsonencode({ InstanceIds = [aws_instance.ssm_host[0].id] })

    retry_policy {
      maximum_retry_attempts       = local.deadline_stop_retry_attempts
      maximum_event_age_in_seconds = local.deadline_stop_max_age_seconds
    }
  }

  depends_on = [aws_iam_role_policy.deadline_stop]
}

# ================================================================ B. budget notification

resource "aws_budgets_budget" "account_monthly" {
  count = local.budget_count

  name         = "${local.name_prefix}-account-monthly"
  budget_type  = "COST"
  time_unit    = "MONTHLY"
  limit_amount = tostring(var.budget_limit_usd)
  limit_unit   = "USD"

  dynamic "notification" {
    for_each = local.budget_actual_thresholds
    content {
      comparison_operator        = "GREATER_THAN"
      threshold                  = notification.value
      threshold_type             = "PERCENTAGE"
      notification_type          = "ACTUAL"
      subscriber_email_addresses = [var.budget_notification_email]
    }
  }

  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 100
    threshold_type             = "PERCENTAGE"
    notification_type          = "FORECASTED"
    subscriber_email_addresses = [var.budget_notification_email]
  }
}
