# The only door. HTTPS always: with your own domain a normal certificate, without one a self-signed
# certificate (the browser warns, but the dashboard password is still never sent in the clear).

locals { own_domain = var.domain_name != "" }

resource "aws_lb" "this" {
  name                       = var.name
  load_balancer_type         = "application"
  subnets                    = var.subnets
  security_groups            = [var.security_group]
  drop_invalid_header_fields = true
  enable_deletion_protection = var.keep_data
}

data "aws_route53_zone" "this" {
  count = local.own_domain ? 1 : 0
  name  = var.zone_name
}

resource "aws_acm_certificate" "real" {
  count             = local.own_domain ? 1 : 0
  domain_name       = var.domain_name
  validation_method = "DNS"
  lifecycle { create_before_destroy = true }
}

resource "aws_route53_record" "proof" {
  count   = local.own_domain ? 1 : 0
  zone_id = data.aws_route53_zone.this[0].zone_id
  name    = tolist(aws_acm_certificate.real[0].domain_validation_options)[0].resource_record_name
  type    = tolist(aws_acm_certificate.real[0].domain_validation_options)[0].resource_record_type
  records = [tolist(aws_acm_certificate.real[0].domain_validation_options)[0].resource_record_value]
  ttl     = 60
}

resource "aws_acm_certificate_validation" "real" {
  count                   = local.own_domain ? 1 : 0
  certificate_arn         = aws_acm_certificate.real[0].arn
  validation_record_fqdns = [aws_route53_record.proof[0].fqdn]
}

resource "aws_route53_record" "alias" {
  count   = local.own_domain ? 1 : 0
  zone_id = data.aws_route53_zone.this[0].zone_id
  name    = var.domain_name
  type    = "A"
  alias {
    name                   = aws_lb.this.dns_name
    zone_id                = aws_lb.this.zone_id
    evaluate_target_health = false
  }
}

resource "tls_private_key" "self" {
  count       = local.own_domain ? 0 : 1
  algorithm   = "ECDSA"
  ecdsa_curve = "P256"
}

resource "tls_self_signed_cert" "self" {
  count                 = local.own_domain ? 0 : 1
  private_key_pem       = tls_private_key.self[0].private_key_pem
  validity_period_hours = 2160
  early_renewal_hours   = 168
  dns_names             = [aws_lb.this.dns_name]
  allowed_uses          = ["digital_signature", "server_auth"]
  subject { common_name = "payorch demo" } # the load balancer's own name can be too long for this field
}

resource "aws_acm_certificate" "self" {
  count            = local.own_domain ? 0 : 1
  private_key      = tls_private_key.self[0].private_key_pem
  certificate_body = tls_self_signed_cert.self[0].cert_pem
  lifecycle { create_before_destroy = true }
}

resource "aws_lb_target_group" "this" {
  for_each             = { api = { port = 8080, health = "/actuator/health/readiness" }, dashboard = { port = 3000, health = "/api/health" } }
  name                 = "${var.name}-${each.key}"
  port                 = each.value.port
  protocol             = "HTTP"
  target_type          = "ip"
  vpc_id               = var.vpc_id
  deregistration_delay = 30 # seconds for running requests to finish; ours take at most 10
  health_check {
    path                = each.value.health
    interval            = 10
    healthy_threshold   = 2
    unhealthy_threshold = 3
  }
}

resource "aws_lb_listener" "https" {
  load_balancer_arn = aws_lb.this.arn
  port              = 443
  protocol          = "HTTPS"
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-2021-06"
  certificate_arn   = local.own_domain ? aws_acm_certificate_validation.real[0].certificate_arn : aws_acm_certificate.self[0].arn
  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.this["dashboard"].arn
  }
}

# Only the merchant API is public. Admin, internal and metrics paths of the API are not in this list,
# so from outside they do not exist; gateways' webhooks come from inside.
resource "aws_lb_listener_rule" "merchant_api" {
  listener_arn = aws_lb_listener.https.arn
  priority     = 10
  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.this["api"].arn
  }
  condition {
    path_pattern { values = ["/v1/payments", "/v1/payments/*"] }
  }
}
