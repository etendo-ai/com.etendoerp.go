#!/usr/bin/env bash
# A candidate can be built and verified before the private network and credentials
# are ready. Neither the mutable tag nor the existing ECS service may move early.
set -euo pipefail
if [[ "$GITHUB_REF_NAME" == develop ]]; then
  cluster=etendo-staging
  ready="${JSREPORT_STAGING_PRIVATE_READY:-}"
else
  cluster=etendo-experimental
  ready="${JSREPORT_EXPERIMENTAL_PRIVATE_READY:-}"
fi
if [[ "$ready" != true ]]; then
  echo "Private renderer migration pending for $cluster. Candidate retained at $JSREPORT_CANDIDATE."
  exit 0
fi

target="$ECR_REGISTRY/$ECR_REPO:${GITHUB_REF_NAME//\//-}"
docker tag "$JSREPORT_CANDIDATE" "$target"
docker push "$target"
aws ecs update-service \
  --cluster "$cluster" \
  --service jsreport-service \
  --force-new-deployment \
  --region "$AWS_REGION"
