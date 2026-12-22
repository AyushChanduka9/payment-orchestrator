locals {
  name  = "payorch"
  image = { for i in ["payments-api", "payments-worker", "simulator", "dashboard", "migrate", "prometheus"] : i => "${var.registry}/payorch/${i}:${var.image_tag}" }
  # Private names, resolved only inside our network.
  zone       = "${local.name}.internal"
  api        = "http://payments-api.${local.zone}:8080"
  worker     = "http://payments-worker.${local.zone}:8081"
  simulator  = "http://simulator.${local.zone}:4000"
  prometheus = "http://prometheus.${local.zone}:9090"

  shared = {
    cluster_arn    = aws_ecs_cluster.this.arn
    cluster_name   = aws_ecs_cluster.this.name
    namespace_id   = aws_service_discovery_private_dns_namespace.this.id
    subnets        = module.network.public_subnets
    security_group = module.network.tasks_group
  }

  java_environment = {
    DB_URL     = "jdbc:postgresql://${module.data.db_host}:5432/payorch?sslmode=require"
    DB_USER    = "payorch_app"
    REDIS_HOST = module.data.redis_host
    # The published development keys are refused at start-up.
    PAYORCH_REQUIRE_REAL_SECRETS = "true"
    PAYORCH_QUEUE_TYPE           = "sqs"
    PAYORCH_QUEUE_SQS_URL        = module.queue.url
    PAYORCH_GATEWAYS_BASE_URL    = "${local.simulator}/gateways"
    # The dashboard shows metrics. Traces have nowhere to go here, so they are not sent.
    OTEL_TRACES_EXPORTER  = "none"
    OTEL_METRICS_EXPORTER = "none"
    OTEL_LOGS_EXPORTER    = "none"

    OTEL_INSTRUMENTATION_SPRING_SCHEDULING_ENABLED = "false"
  }
  java_secrets = {
    DB_PASSWORD       = local.secret.db_password
    PAYORCH_ADMIN_KEY = local.secret.admin_key
  }

  # Both services bring the database up to date before they start. Whoever comes first does it.
  migrate = {
    image = local.image["migrate"]
    environment = {
      FLYWAY_URL                               = "jdbc:postgresql://${module.data.db_host}:5432/payorch?sslmode=require"
      FLYWAY_USER                              = "payorch"
      FLYWAY_CONNECT_RETRIES                   = "10"
      FLYWAY_PLACEHOLDERS_MERCHANT_WEBHOOK_URL = var.merchant_webhook_url
    }
    secrets = {
      FLYWAY_PASSWORD                      = "${module.data.db_owner_secret}:password::"
      FLYWAY_PLACEHOLDERS_APP_PASSWORD     = local.secret.db_password
      FLYWAY_PLACEHOLDERS_MERCHANT_KEY     = local.secret.merchant_key
      FLYWAY_PLACEHOLDERS_MERCHANT_SIGNING = local.secret.merchant_signing
    }
  }
  java_secret_arns = [aws_secretsmanager_secret.app.arn, module.data.db_owner_secret]
}

module "network" {
  source        = "../modules/network"
  name          = local.name
  allowed_cidrs = var.allowed_cidrs
}

module "data" {
  source            = "../modules/data"
  name              = local.name
  subnets           = module.network.data_subnets
  security_group    = module.network.data_group
  db_instance_class = var.db_instance_class
  redis_node_type   = var.redis_node_type
  keep_data         = var.keep_data
}

module "queue" {
  source = "../modules/queue"
  name   = "${local.name}-events"
}

module "edge" {
  source         = "../modules/edge"
  name           = local.name
  vpc_id         = module.network.vpc_id
  subnets        = module.network.public_subnets
  security_group = module.network.alb_group
  domain_name    = var.domain_name
  zone_name      = var.zone_name
  keep_data      = var.keep_data
}

resource "aws_ecs_cluster" "this" {
  name = local.name
  setting {
    name  = "containerInsights"
    value = "disabled" # costs extra per metric; the alarms do not need it
  }
}

resource "aws_ecs_cluster_capacity_providers" "this" {
  cluster_name       = aws_ecs_cluster.this.name
  capacity_providers = ["FARGATE", "FARGATE_SPOT"]
}

resource "aws_service_discovery_private_dns_namespace" "this" {
  name = local.zone
  vpc  = module.network.vpc_id
}

module "api" {
  source           = "../modules/service"
  prefix           = local.name
  name             = "payments-api"
  image            = local.image["payments-api"]
  port             = 8080
  cpu              = var.api_size.cpu
  memory           = var.api_size.memory
  min_tasks        = var.api_size.min
  max_tasks        = var.api_size.max
  spot             = !var.keep_data
  start_seconds    = 120
  health_command   = "curl -fsS http://localhost:8080/actuator/health/readiness"
  environment      = merge(local.java_environment, { OTEL_SERVICE_NAME = "payments-api" })
  secret_arns      = local.java_secret_arns
  migrate          = local.migrate
  target_group_arn = module.edge.target_groups["api"]
  secrets = merge(local.java_secrets, {
    PAYORCH_GATEWAYS_ALPHA_WEBHOOKSECRET = local.secret.gateway_alpha
    PAYORCH_GATEWAYS_BETA_WEBHOOKSECRET  = local.secret.gateway_beta
    PAYORCH_GATEWAYS_GAMMA_WEBHOOKSECRET = local.secret.gateway_gamma
  })

  cluster_arn    = local.shared.cluster_arn
  cluster_name   = local.shared.cluster_name
  namespace_id   = local.shared.namespace_id
  subnets        = local.shared.subnets
  security_group = local.shared.security_group
  depends_on     = [module.edge, aws_ecs_cluster_capacity_providers.this]
}

data "aws_iam_policy_document" "worker" {
  statement {
    actions   = ["sqs:SendMessage", "sqs:ReceiveMessage", "sqs:DeleteMessage"]
    resources = [module.queue.arn]
  }
}

module "worker" {
  source         = "../modules/service"
  prefix         = local.name
  name           = "payments-worker"
  image          = local.image["payments-worker"]
  port           = 8081
  cpu            = var.worker_size.cpu
  memory         = var.worker_size.memory
  min_tasks      = var.worker_size.min
  max_tasks      = var.worker_size.max
  scale_on_queue = module.queue.name
  spot           = !var.keep_data
  start_seconds  = 120
  health_command = "curl -fsS http://localhost:8081/actuator/health/readiness"
  environment = merge(local.java_environment, {
    OTEL_SERVICE_NAME = "payments-worker"
    # The simulator forgets past days when it restarts, so reconciliation runs on demand.
    PAYORCH_RECON_DAILY = "false"
  })
  secrets     = local.java_secrets
  secret_arns = local.java_secret_arns
  migrate     = local.migrate
  policies    = [data.aws_iam_policy_document.worker.json]

  cluster_arn    = local.shared.cluster_arn
  cluster_name   = local.shared.cluster_name
  namespace_id   = local.shared.namespace_id
  subnets        = local.shared.subnets
  security_group = local.shared.security_group
  depends_on     = [aws_ecs_cluster_capacity_providers.this]
}

# The simulated gateways. Their record of what really happened is in memory: one copy, and not on
# spot capacity, which could vanish in the middle of a demo.
module "simulator" {
  source         = "../modules/service"
  prefix         = local.name
  name           = "simulator"
  image          = local.image["simulator"]
  port           = 4000
  cpu            = 512
  memory         = 1024
  single         = true
  spot           = false
  health_command = "wget -qO- http://127.0.0.1:4000/health"
  environment = {
    SIM_WEBHOOK_BASE_URL = "${local.api}/v1/gateways"
    DRIVE_API_URL        = local.api
    SCENARIO_DIR         = "/app/bench/scenarios"
  }
  secrets = {
    DRIVE_API_KEY        = local.secret.merchant_key
    WEBHOOK_SECRET_ALPHA = local.secret.gateway_alpha
    WEBHOOK_SECRET_BETA  = local.secret.gateway_beta
    WEBHOOK_SECRET_GAMMA = local.secret.gateway_gamma
    ADMIN_KEY            = local.secret.admin_key # only read by the smoke test, a one-off copy of this task
  }
  secret_arns = [aws_secretsmanager_secret.app.arn]

  cluster_arn    = local.shared.cluster_arn
  cluster_name   = local.shared.cluster_name
  namespace_id   = local.shared.namespace_id
  subnets        = local.shared.subnets
  security_group = local.shared.security_group
  depends_on     = [aws_ecs_cluster_capacity_providers.this]
}

module "prometheus" {
  source         = "../modules/service"
  prefix         = local.name
  name           = "prometheus"
  image          = local.image["prometheus"]
  port           = 9090
  cpu            = 256
  memory         = 512
  single         = true
  spot           = !var.keep_data
  health_command = "wget -qO- http://127.0.0.1:9090/-/healthy"

  cluster_arn    = local.shared.cluster_arn
  cluster_name   = local.shared.cluster_name
  namespace_id   = local.shared.namespace_id
  subnets        = local.shared.subnets
  security_group = local.shared.security_group
  depends_on     = [aws_ecs_cluster_capacity_providers.this]
}

module "dashboard" {
  source           = "../modules/service"
  prefix           = local.name
  name             = "dashboard"
  image            = local.image["dashboard"]
  port             = 3000
  cpu              = 256
  memory           = 512
  spot             = !var.keep_data
  health_command   = "wget -qO- http://127.0.0.1:3000/api/health"
  target_group_arn = module.edge.target_groups["dashboard"]
  environment = {
    API_URL          = local.api
    SIM_URL          = local.simulator
    PROMETHEUS_URL   = local.prometheus
    DASHBOARD_ORIGIN = "https://${module.edge.host}"
  }
  secrets = {
    ADMIN_KEY          = local.secret.admin_key
    MERCHANT_KEY       = local.secret.merchant_key # the pretend shop at /checkout
    DASHBOARD_PASSWORD = local.secret.dashboard_password
  }
  secret_arns = [aws_secretsmanager_secret.app.arn]

  cluster_arn    = local.shared.cluster_arn
  cluster_name   = local.shared.cluster_name
  namespace_id   = local.shared.namespace_id
  subnets        = local.shared.subnets
  security_group = local.shared.security_group
  depends_on     = [module.edge, aws_ecs_cluster_capacity_providers.this]
}

module "alarms" {
  source            = "../modules/alarms"
  name              = local.name
  alert_email       = var.alert_email
  log_groups        = { api = module.api.log_group, worker = module.worker.log_group }
  queue_name        = module.queue.name
  dead_queue_name   = module.queue.dead_name
  alb_suffix        = module.edge.alb_suffix
  api_target_suffix = module.edge.target_group_suffixes["api"]
  db_id             = module.data.db_id
}
