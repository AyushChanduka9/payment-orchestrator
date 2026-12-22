# Here and not in the stack, because its job is to notice a stack that somebody forgot to destroy.
# It warns; it does not stop anything. AWS updates the numbers a few times a day.
resource "aws_budgets_budget" "monthly" {
  name         = "payorch"
  budget_type  = "COST"
  limit_amount = tostring(var.monthly_budget_usd)
  limit_unit   = "USD"
  time_unit    = "MONTHLY"
  dynamic "notification" {
    for_each = [{ kind = "ACTUAL", percent = 50 }, { kind = "ACTUAL", percent = 100 }, { kind = "FORECASTED", percent = 100 }]
    content {
      comparison_operator        = "GREATER_THAN"
      threshold                  = notification.value.percent
      threshold_type             = "PERCENTAGE"
      notification_type          = notification.value.kind
      subscriber_email_addresses = [var.alert_email]
    }
  }
}
