#!/bin/sh
# One-shot MinIO set-up for the local stack (backlog BE1-13, tech-design §A5.4).
# Idempotent: run it as often as you like.
#
#   nivas-uploads  private; browsers PUT originals to incoming/{ownerId}/{mediaId}
#                  with presigned URLs; objects under incoming/ expire after 7 days
#                  (a backstop: the service deletes each original after processing)
#   nivas-media    anonymous download; re-encoded derivatives under m/{mediaId}/
#
# Also creates the listing-service's own access key, limited to these two buckets.
set -eu

mc alias set local "$MINIO_URL" "$MINIO_ROOT_USER" "$MINIO_ROOT_PASSWORD" >/dev/null

mc mb --ignore-existing local/nivas-uploads
mc mb --ignore-existing local/nivas-media

mc anonymous set none local/nivas-uploads
mc anonymous set download local/nivas-media

mc ilm rule import local/nivas-uploads < /init/uploads-lifecycle.json

mc admin policy create local nivas-media-service /init/media-service-policy.json
if ! mc admin user info local "$NIVAS_MEDIA_S3_ACCESS_KEY" >/dev/null 2>&1; then
  mc admin user add local "$NIVAS_MEDIA_S3_ACCESS_KEY" "$NIVAS_MEDIA_S3_SECRET_KEY"
fi
# Attaching an already-attached policy is an error; that is fine here.
mc admin policy attach local nivas-media-service --user "$NIVAS_MEDIA_S3_ACCESS_KEY" >/dev/null 2>&1 || true

echo "MinIO ready: nivas-uploads (private, 7-day incoming/ lifecycle), nivas-media (public read)"
