# One service on Fargate: its log, its permissions, its task and how many of them run.

data "aws_region" "current" {}

locals {
  log = {
    logDriver = "awslogs"
    options = {
      awslogs-group         = aws_cloudwatch_log_group.this.name
      awslogs-region        = data.aws_region.current.region
      awslogs-stream-prefix = var.name
    }
  }
  migrate = var.migrate == null ? [] : [{
    name             = "migrate"
    image            = var.migrate.image
    essential        = false # it ends, and that is fine
    environment      = [for k, v in var.migrate.environment : { name = k, value = v }]
    secrets          = [for k, v in var.migrate.secrets : { name = k, valueFrom = v }]
    logConfiguration = local.log
  }]
}

resource "aws_cloudwatch_log_group" "this" {
  name              = "/${var.prefix}/${var.name}"
  retention_in_days = 14
}

data "aws_iam_policy_document" "tasks_assume" {
  statement {
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["ecs-tasks.amazonaws.com"]
    }
  }
}

# Used by ECS to START the task: fetch the image, write logs, read exactly these secrets.
resource "aws_iam_role" "start" {
  name               = "payorch-task-${var.name}-start"
  assume_role_policy = data.aws_iam_policy_document.tasks_assume.json
}

data "aws_iam_policy_document" "start" {
  statement {
    actions   = ["ecr:GetAuthorizationToken"] # has no resource to limit it to
    resources = ["*"]
  }
  statement {
    actions   = ["ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer"]
    resources = ["arn:aws:ecr:*:*:repository/payorch/*"]
  }
  statement {
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${aws_cloudwatch_log_group.this.arn}:*"]
  }
  dynamic "statement" {
    for_each = length(var.secret_arns) == 0 ? [] : [1]
    content {
      actions   = ["secretsmanager:GetSecretValue"]
      resources = var.secret_arns
    }
  }
}

resource "aws_iam_role_policy" "start" {
  name   = "start"
  role   = aws_iam_role.start.id
  policy = data.aws_iam_policy_document.start.json
}

# Used by OUR CODE while it runs. Most services need nothing from AWS and get nothing.
resource "aws_iam_role" "run" {
  name               = "payorch-task-${var.name}-run"
  assume_role_policy = data.aws_iam_policy_document.tasks_assume.json
}

resource "aws_iam_role_policy" "run" {
  count  = length(var.policies)
  name   = "run-${count.index}"
  role   = aws_iam_role.run.id
  policy = var.policies[count.index]
}

resource "aws_ecs_task_definition" "this" {
  family                   = "${var.prefix}-${var.name}"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = var.cpu
  memory                   = var.memory
  execution_role_arn       = aws_iam_role.start.arn
  task_role_arn            = aws_iam_role.run.arn
  container_definitions = jsonencode(concat(local.migrate, [merge({
    name             = var.name
    image            = var.image
    essential        = true
    portMappings     = [{ containerPort = var.port, protocol = "tcp" }]
    environment      = [for k, v in var.environment : { name = k, value = v }]
    secrets          = [for k, v in var.secrets : { name = k, valueFrom = v }]
    logConfiguration = local.log
    # Spring finishes the payments it is working on before it stops; the default would be 30 s too.
    stopTimeout = 60
    healthCheck = {
      command     = ["CMD-SHELL", var.health_command]
      interval    = 10
      timeout     = 5
      retries     = 3
      startPeriod = var.start_seconds
    }
    }, var.migrate == null ? {} : {
    # The service only starts once the database has the tables it expects.
    dependsOn = [{ containerName = "migrate", condition = "SUCCESS" }]
  })]))
}

resource "aws_service_discovery_service" "this" {
  name = var.name
  dns_config {
    namespace_id   = var.namespace_id
    routing_policy = "MULTIVALUE"
    dns_records {
      type = "A"
      ttl  = 10
    }
  }
}

resource "aws_ecs_service" "this" {
  name                              = var.name
  cluster                           = var.cluster_arn
  task_definition                   = aws_ecs_task_definition.this.arn
  desired_count                     = var.min_tasks
  health_check_grace_period_seconds = var.target_group_arn == null ? null : var.start_seconds + 60
  enable_ecs_managed_tags           = true
  propagate_tags                    = "SERVICE"
  wait_for_steady_state             = true # so "apply" fails if the new version does not run

  capacity_provider_strategy {
    capacity_provider = var.spot ? "FARGATE_SPOT" : "FARGATE"
    weight            = 1
  }

  # Rolling update: start the new tasks, wait until they are healthy, then stop the old ones.
  # A service that may not run twice (its state is in memory) stops first.
  deployment_minimum_healthy_percent = var.single ? 0 : 100
  deployment_maximum_percent         = var.single ? 100 : 200
  deployment_circuit_breaker {
    enable   = true
    rollback = true # new tasks keep dying: go back to the version before
  }

  network_configuration {
    subnets          = var.subnets
    security_groups  = [var.security_group]
    assign_public_ip = true # the way out; see modules/network
  }

  service_registries { registry_arn = aws_service_discovery_service.this.arn }

  dynamic "load_balancer" {
    for_each = var.target_group_arn == null ? [] : [1]
    content {
      target_group_arn = var.target_group_arn
      container_name   = var.name
      container_port   = var.port
    }
  }

  lifecycle { ignore_changes = [desired_count] } # autoscaling owns it
}

resource "aws_appautoscaling_target" "this" {
  count              = var.max_tasks > var.min_tasks ? 1 : 0
  service_namespace  = "ecs"
  resource_id        = "service/${var.cluster_name}/${aws_ecs_service.this.name}"
  scalable_dimension = "ecs:service:DesiredCount"
  min_capacity       = var.min_tasks
  max_capacity       = var.max_tasks
}

resource "aws_appautoscaling_policy" "cpu" {
  count              = length(aws_appautoscaling_target.this)
  name               = "cpu"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.this[0].service_namespace
  resource_id        = aws_appautoscaling_target.this[0].resource_id
  scalable_dimension = aws_appautoscaling_target.this[0].scalable_dimension
  target_tracking_scaling_policy_configuration {
    target_value       = 60
    scale_in_cooldown  = 300
    scale_out_cooldown = 60
    predefined_metric_specification { predefined_metric_type = "ECSServiceAverageCPUUtilization" }
  }
}

resource "aws_appautoscaling_policy" "queue" {
  count              = var.scale_on_queue == null ? 0 : length(aws_appautoscaling_target.this)
  name               = "queue"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.this[0].service_namespace
  resource_id        = aws_appautoscaling_target.this[0].resource_id
  scalable_dimension = aws_appautoscaling_target.this[0].scalable_dimension
  target_tracking_scaling_policy_configuration {
    target_value       = 1000 # waiting messages
    scale_in_cooldown  = 300
    scale_out_cooldown = 60
    customized_metric_specification {
      namespace   = "AWS/SQS"
      metric_name = "ApproximateNumberOfMessagesVisible"
      statistic   = "Average"
      dimensions {
        name  = "QueueName"
        value = var.scale_on_queue
      }
    }
  }
}
