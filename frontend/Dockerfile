# syntax=docker/dockerfile:1

# ==============================================================================
# Stage 1 — Validate TypeScript and build production Vite bundle with Node 24
# ==============================================================================
FROM node:24.24.0-alpine AS builder

WORKDIR /workspace

# Install exact dependencies from committed package-lock.json.
COPY package.json package-lock.json ./
RUN npm ci --no-audit --no-fund

# Copy source and build production static assets (no dev server, no secrets).
COPY index.html tsconfig.json tsconfig.app.json tsconfig.node.json vite.config.ts eslint.config.js ./
COPY public/ public/
COPY src/ src/

RUN npm run typecheck && npm run build

# ==============================================================================
# Stage 2 — Serve compiled SPA via unprivileged Nginx 1.30 (non-root UID 101)
# ==============================================================================
FROM nginx/nginx-unprivileged:1.30.9-alpine AS runtime

LABEL org.opencontainers.image.title="OBSTRIX Frontend & Edge Proxy" \
      org.opencontainers.image.description="Unprivileged Nginx serving OBSTRIX SPA, /api proxy, and S3 gateway"

# Restrict envsubst to OBSTRIX template vars so standard Nginx $variables remain intact.
ENV NGINX_ENVSUBST_FILTER="^(BACKEND_|SEAWEEDFS_|S3_|OBSTRIX_)" \
    BACKEND_UPSTREAM="http://backend:8080" \
    SEAWEEDFS_UPSTREAM="http://seaweedfs:8333" \
    S3_BUCKET="obstrix-data" \
    S3_PUBLIC_ORIGIN="http://127.0.0.1:9334" \
    OBSTRIX_HTTP_PORT="8080" \
    OBSTRIX_STORAGE_PROXY_PORT="8334"

# Copy main nginx.conf (safe logging format, server_tokens off, compression) and site template.
COPY --chown=nginx:nginx nginx/nginx.conf /etc/nginx/nginx.conf
COPY --chown=nginx:nginx nginx/default.conf.template /etc/nginx/templates/default.conf.template
COPY --from=builder --chown=nginx:nginx /workspace/dist /usr/share/nginx/html

# Unprivileged Nginx listens on non-privileged ports only.
EXPOSE 8080 8334

HEALTHCHECK --interval=10s --timeout=5s --start-period=10s --retries=6 \
    CMD wget -qO- http://127.0.0.1:8080/healthz | grep -q '^ok$' || exit 1

USER nginx
