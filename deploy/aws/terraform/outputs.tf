output "alb_dns_name" {
  value = aws_lb.main.dns_name
}

output "server_public_ips" {
  description = "a, b 순서"
  value       = aws_instance.app[*].public_ip
}

output "db_url" {
  description = "서버의 app.env 에 넣을 DB_URL"
  value       = "jdbc:postgresql://${aws_db_instance.main.address}:5432/oneulmwohae"
}

output "traffic_listener_arn" {
  value = aws_lb_listener.traffic.arn
}

output "target_group_arns" {
  value = { for color, tg in aws_lb_target_group.app : color => tg.arn }
}

output "https_enabled" {
  value = local.https
}
