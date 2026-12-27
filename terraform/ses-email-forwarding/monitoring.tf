locals {
  # Fall back to the first forwarding address when alarm_email is not set.
  alarm_email = coalesce(var.alarm_email, var.forward_to[0])
  # Per-stack metric names, so two stacks in one account do not share them.
  from_disagreement_metric = "${replace(var.domain, ".", "-")}-from-parse-disagreement"
  large_message_metric     = "${replace(var.domain, ".", "-")}-message-over-10mb"
  not_forwarded_metric     = "${replace(var.domain, ".", "-")}-messages-not-forwarded"
}

# ──────────────────────────────────────────────────────────────────────────────
# SNS Topic — alarm notifications for the email forwarder
# ──────────────────────────────────────────────────────────────────────────────

resource "aws_sns_topic" "forwarder_alarms" {
  count = var.enable_monitoring ? 1 : 0

  name         = "${replace(var.domain, ".", "-")}-email-forwarder-alarms"
  display_name = "${var.domain} Email Forwarder Alarms"
}

resource "aws_sns_topic_policy" "forwarder_alarms" {
  count = var.enable_monitoring ? 1 : 0

  arn = aws_sns_topic.forwarder_alarms[0].arn

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid    = "AllowCloudWatchAlarms"
        Effect = "Allow"
        Principal = {
          Service = "cloudwatch.amazonaws.com"
        }
        Action   = "SNS:Publish"
        Resource = aws_sns_topic.forwarder_alarms[0].arn
        Condition = {
          StringEquals = {
            "aws:SourceAccount" = data.aws_caller_identity.current.account_id
          }
        }
      }
    ]
  })
}

# The SNS email subscription must be confirmed once via the email that AWS
# sends to the alarm_email address after the first apply.
resource "aws_sns_topic_subscription" "forwarder_alarms_email" {
  count = var.enable_monitoring ? 1 : 0

  topic_arn = aws_sns_topic.forwarder_alarms[0].arn
  protocol  = "email"
  endpoint  = local.alarm_email
}

# ──────────────────────────────────────────────────────────────────────────────
# CloudWatch Alarm — Lambda forwarder errors
# ──────────────────────────────────────────────────────────────────────────────

resource "aws_cloudwatch_metric_alarm" "forwarder_errors" {
  count = var.enable_monitoring ? 1 : 0

  alarm_name          = "${replace(var.domain, ".", "-")}-email-forwarder-errors"
  alarm_description   = "Email forwarder Lambda is experiencing errors -- check CloudWatch Logs for details"
  comparison_operator = "GreaterThanOrEqualToThreshold"
  evaluation_periods  = 1
  threshold           = 1
  treat_missing_data  = "notBreaching"

  metric_name = "Errors"
  namespace   = "AWS/Lambda"
  period      = 300
  statistic   = "Sum"

  dimensions = {
    FunctionName = aws_lambda_function.forwarder.function_name
  }

  alarm_actions = [aws_sns_topic.forwarder_alarms[0].arn]
  ok_actions    = [aws_sns_topic.forwarder_alarms[0].arn]
}

# ──────────────────────────────────────────────────────────────────────────────
# CloudWatch Alarm — SES and the forwarder read a From header differently
# ──────────────────────────────────────────────────────────────────────────────
# Such a message is dropped without an error, so the Errors alarm above never
# sees it. Counting the drop reason logged by lambda/index.js shows whether
# real mail is being lost to a parser difference.

resource "aws_cloudwatch_log_metric_filter" "forwarder_from_disagreement" {
  count = var.enable_monitoring ? 1 : 0

  name           = "${replace(var.domain, ".", "-")}-email-forwarder-from-disagreement"
  log_group_name = aws_cloudwatch_log_group.forwarder.name
  pattern        = "\"SES and the forwarder disagree\""

  metric_transformation {
    name          = local.from_disagreement_metric
    namespace     = "EmailForwarder"
    value         = "1"
    default_value = "0"
  }
}

resource "aws_cloudwatch_metric_alarm" "forwarder_from_disagreement" {
  count = var.enable_monitoring ? 1 : 0

  alarm_name          = "${replace(var.domain, ".", "-")}-email-forwarder-from-disagreement"
  alarm_description   = "Email forwarder dropped a message because SES and the Lambda read its From header differently -- check CloudWatch Logs"
  comparison_operator = "GreaterThanOrEqualToThreshold"
  evaluation_periods  = 1
  threshold           = 1
  treat_missing_data  = "notBreaching"

  metric_name = local.from_disagreement_metric
  namespace   = "EmailForwarder"
  period      = 300
  statistic   = "Sum"

  alarm_actions = [aws_sns_topic.forwarder_alarms[0].arn]
  ok_actions    = [aws_sns_topic.forwarder_alarms[0].arn]
  depends_on    = [aws_cloudwatch_log_metric_filter.forwarder_from_disagreement]
}

# ──────────────────────────────────────────────────────────────────────────────
# CloudWatch Alarm — a message too large to forward
# ──────────────────────────────────────────────────────────────────────────────
# The forwarder leaves a message over the SES send limit in S3 without an error,
# so this alarm is how its owner learns to fetch it from the bucket. A virus
# FAIL is dropped before the size check, so it never raises this alarm.

resource "aws_cloudwatch_log_metric_filter" "forwarder_large_message" {
  count = var.enable_monitoring ? 1 : 0

  name           = "${replace(var.domain, ".", "-")}-email-forwarder-large-message"
  log_group_name = aws_cloudwatch_log_group.forwarder.name
  pattern        = "\"message over 10 MB\""

  metric_transformation {
    name          = local.large_message_metric
    namespace     = "EmailForwarder"
    value         = "1"
    default_value = "0"
  }
}

resource "aws_cloudwatch_metric_alarm" "forwarder_large_message" {
  count = var.enable_monitoring ? 1 : 0

  alarm_name          = "${replace(var.domain, ".", "-")}-email-forwarder-large-message"
  alarm_description   = "Email forwarder left in S3 a message larger than 10 MB as it would be sent (measured as stored) -- check CloudWatch Logs for its message id, size and SES verdicts"
  comparison_operator = "GreaterThanOrEqualToThreshold"
  evaluation_periods  = 1
  threshold           = 1
  treat_missing_data  = "notBreaching"

  metric_name = local.large_message_metric
  namespace   = "EmailForwarder"
  period      = 300
  statistic   = "Sum"

  alarm_actions = [aws_sns_topic.forwarder_alarms[0].arn]
  ok_actions    = [aws_sns_topic.forwarder_alarms[0].arn]
  depends_on    = [aws_cloudwatch_log_metric_filter.forwarder_large_message]
}

# ──────────────────────────────────────────────────────────────────────────────
# Metric — every message the forwarder drops (no alarm)
# ──────────────────────────────────────────────────────────────────────────────

resource "aws_cloudwatch_log_metric_filter" "forwarder_not_forwarded" {
  count = var.enable_monitoring ? 1 : 0

  name           = "${replace(var.domain, ".", "-")}-email-forwarder-not-forwarded"
  log_group_name = aws_cloudwatch_log_group.forwarder.name
  pattern        = "\"Not forwarding message\""

  metric_transformation {
    name          = local.not_forwarded_metric
    namespace     = "EmailForwarder"
    value         = "1"
    default_value = "0"
  }
}
