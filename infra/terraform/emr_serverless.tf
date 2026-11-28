# EMR Serverless Spark application (HA63).
# - x86_64, release label from var.release_label (Ohio availability: human pre-apply check).
# - Maximum capacity 16 vCPU / 64 GB / 100 GB disk: a hard ceiling on concurrent workers. The
#   scripted job (driver + 2 executors, 4 vCPU and 12g each plus overhead, 20G disk each) fits
#   well inside it.
# - NO initial (pre-warmed) capacity: no initial_capacity block, so nothing bills while idle.
# - Auto-start on; auto-stop after 5 idle minutes.
# - No VPC (no network_configuration block), no EMR Studio, no interactive endpoints.
#
# Every argument below is UNVERIFIED against the locked hashicorp/aws 6.x documentation.
# Arguments marked "UNVERIFIED (higher risk)" are the ones the human must check first.

resource "aws_emrserverless_application" "spark" {
  name          = local.application_name
  release_label = var.release_label
  type          = "spark" # UNVERIFIED (higher risk): accepted spelling/case ("spark" vs "SPARK").
  architecture  = "X86_64"

  maximum_capacity {
    cpu    = "16 vCPU"
    memory = "64 GB"
    disk   = "100 GB" # UNVERIFIED: disk inside maximum_capacity.
  }

  auto_start_configuration {
    enabled = true
  }

  auto_stop_configuration {
    enabled              = true
    idle_timeout_minutes = 5
  }

  # No EMR Studio and no interactive (Livy) endpoint: the scripted workflow does not need them.
  # UNVERIFIED (higher risk): block and argument names, and that 6.x accepts both as false.
  interactive_configuration {
    livy_endpoint_enabled = false
    studio_enabled        = false
  }
}
