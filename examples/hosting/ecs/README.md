# MockServer on Amazon ECS (Fargate)

## What it demonstrates

`mockserver-task-definition.json` is a Fargate task definition for one MockServer
container, with a container health check that works on the shell-less image.

- **Health check:** ECS ignores the image's own `HEALTHCHECK`, so the task definition
  declares one. The image is distroless and has no shell, so the check uses the exec
  form (`CMD`, not `CMD-SHELL`) and runs the static `/mockserver-healthcheck` binary
  that ships in every MockServer server image. It runs inside the container and
  sends `PUT /mockserver/status` to `localhost`. For a load balancer target group,
  use `GET /mockserver/ready` as the health check path.
- **Proxying:** unmatched requests get a 404 instead of being proxied, and forwards to
  private, loopback or cloud-metadata addresses are refused. Remove
  `MOCKSERVER_FORWARD_PROXY_BLOCK_PRIVATE_NETWORKS` if a mock must forward to one.
- **Image:** pulled from Amazon ECR Public, which avoids Docker Hub rate limits;
  `mockserver/mockserver:9.4.1` on Docker Hub is the same image.
- **One task per team:** each task keeps its own expectations and request log, so do
  not put several tasks behind one load balancer unless they load the same
  expectations at start and nobody verifies requests.

## Prerequisites

- An ECS cluster, a subnet and a security group that allows TCP 1080 from your clients only.
  Anyone who can reach port 1080 can change the expectations, so keep it off the internet
  or turn on [control-plane authentication](https://www.mock-server.com/mock_server/control_plane_authorisation.html)
- A subnet that can reach `public.ecr.aws` to pull the image: a private subnet with a NAT
  gateway, or a public subnet with `assignPublicIp=ENABLED` in the network configuration
- An `ecsTaskExecutionRole` with the `AmazonECSTaskExecutionRolePolicy` managed policy
  (replace the account ID `123456789012` in `executionRoleArn`). That policy can write
  log streams but cannot create the log group, so the first step below creates it
- The AWS CLI; change `awslogs-region` to your region

## Run

```bash
aws logs create-log-group --log-group-name /ecs/mockserver
aws ecs register-task-definition --cli-input-json file://mockserver-task-definition.json
aws ecs create-service --cluster <cluster> --service-name mockserver \
  --task-definition mockserver --desired-count 1 --launch-type FARGATE \
  --network-configuration "awsvpcConfiguration={subnets=[<subnet>],securityGroups=[<sg>]}"
aws ecs describe-tasks --cluster <cluster> \
  --tasks "$(aws ecs list-tasks --cluster <cluster> --service-name mockserver --query 'taskArns[0]' --output text)" \
  --query 'tasks[0].healthStatus'
```

## Expected output

After about 30 seconds the task reports:

```
"HEALTHY"
```
