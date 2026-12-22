# What a person must hear about. Business alarms come from the services' log lines, because those
# lines are written exactly when something is wrong with money; infrastructure alarms from AWS.

# Not encrypted on purpose: CloudWatch may not use the free AWS-managed key, so with it every alarm
# would be dropped silently. The messages hold no payment data.
resource "aws_sns_topic" "alerts" {
  name = "${var.name}-alerts"
}

resource "aws_sns_topic_subscription" "email" {
  topic_arn = aws_sns_topic.alerts.arn
  protocol  = "email"
  endpoint  = var.alert_email
}

locals {
  space = "PayOrch"
  # Log line starts with ... in the log of ...
  log_alarms = {
    double-charge  = { log = "both", pattern = "DOUBLE CHARGE DETECTED", text = "A customer was charged twice. The second charge is being reversed; check that it happened." }
    needs-human    = { log = "both", pattern = "NEEDS A HUMAN", text = "A refund or reversal could not be completed." }
    unresolved     = { log = "both", pattern = "parked as needs_review", text = "We still do not know whether a customer was charged." }
    reconciliation = { log = "worker", pattern = "RECONCILIATION DIFFERENCES", text = "A gateway's settlement file and our books disagree." }
    webhook-dead   = { log = "worker", pattern = "MERCHANT WEBHOOK GIVEN UP", text = "A merchant was not told about an event." }
  }
  filters = merge([for k, a in local.log_alarms : {
    for s, group in var.log_groups : "${k}-${s}" => { alarm = k, pattern = a.pattern, group = group } if a.log == "both" || a.log == s
  }]...)
}

resource "aws_cloudwatch_log_metric_filter" "money" {
  for_each       = local.filters
  name           = each.key
  log_group_name = each.value.group
  pattern        = "\"${each.value.pattern}\""
  metric_transformation {
    namespace = local.space
    name      = each.value.alarm
    value     = "1"
  }
}

resource "aws_cloudwatch_metric_alarm" "money" {
  for_each            = local.log_alarms
  alarm_name          = "${var.name}-${each.key}"
  alarm_description   = each.value.text
  namespace           = local.space
  metric_name         = each.key
  statistic           = "Sum"
  period              = 60
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alerts.arn]
}

# The invariant checker reports a number every minute, zero included. So silence is an alarm as well:
# it means that nobody is checking.
resource "aws_cloudwatch_log_metric_filter" "invariants" {
  name           = "invariants"
  log_group_name = var.log_groups["worker"]
  pattern        = "{ $.invariant_violations = * }"
  metric_transformation {
    namespace = local.space
    name      = "invariant-violations"
    value     = "$.invariant_violations"
  }
}

resource "aws_cloudwatch_metric_alarm" "invariants" {
  alarm_name          = "${var.name}-invariants"
  alarm_description   = "The books are inconsistent, or the check has stopped running."
  namespace           = local.space
  metric_name         = "invariant-violations"
  statistic           = "Maximum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "breaching"
  alarm_actions       = [aws_sns_topic.alerts.arn]
}

locals {
  aws_alarms = {
    queue-age    = { ns = "AWS/SQS", metric = "ApproximateAgeOfOldestMessage", stat = "Maximum", limit = 120, minutes = 3, dims = { QueueName = var.queue_name }, text = "Events wait more than 2 minutes: the worker is down or too slow." }
    dead-letters = { ns = "AWS/SQS", metric = "ApproximateNumberOfMessagesVisible", stat = "Maximum", limit = 0, minutes = 1, dims = { QueueName = var.dead_queue_name }, text = "An event could not be handled after 5 tries." }
    api-errors   = { ns = "AWS/ApplicationELB", metric = "HTTPCode_Target_5XX_Count", stat = "Sum", limit = 10, minutes = 5, dims = { LoadBalancer = var.alb_suffix }, text = "Requests fail with a server error." }
    api-slow     = { ns = "AWS/ApplicationELB", metric = "TargetResponseTime", stat = "p99", limit = 5, minutes = 5, dims = { LoadBalancer = var.alb_suffix, TargetGroup = var.api_target_suffix }, text = "1 payment in 100 takes more than 5 seconds." }
    api-down     = { ns = "AWS/ApplicationELB", metric = "UnHealthyHostCount", stat = "Maximum", limit = 0, minutes = 3, dims = { LoadBalancer = var.alb_suffix, TargetGroup = var.api_target_suffix }, text = "A copy of the API fails its health check." }
    db-cpu       = { ns = "AWS/RDS", metric = "CPUUtilization", stat = "Average", limit = 85, minutes = 10, dims = { DBInstanceIdentifier = var.db_id }, text = "The database is near its limit." }
  }
}

resource "aws_cloudwatch_metric_alarm" "aws" {
  for_each            = local.aws_alarms
  alarm_name          = "${var.name}-${each.key}"
  alarm_description   = each.value.text
  namespace           = each.value.ns
  metric_name         = each.value.metric
  statistic           = startswith(each.value.stat, "p") ? null : each.value.stat
  extended_statistic  = startswith(each.value.stat, "p") ? each.value.stat : null
  dimensions          = each.value.dims
  period              = 60
  evaluation_periods  = each.value.minutes
  threshold           = each.value.limit
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alerts.arn]
}

resource "aws_cloudwatch_metric_alarm" "db_storage" {
  alarm_name          = "${var.name}-db-storage"
  alarm_description   = "The database has less than 2 GB of disk left."
  namespace           = "AWS/RDS"
  metric_name         = "FreeStorageSpace"
  statistic           = "Minimum"
  dimensions          = { DBInstanceIdentifier = var.db_id }
  period              = 300
  evaluation_periods  = 1
  threshold           = 2 * pow(1024, 3)
  comparison_operator = "LessThanThreshold"
  alarm_actions       = [aws_sns_topic.alerts.arn]
}
