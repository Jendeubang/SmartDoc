# syntax=docker/dockerfile:1.7
FROM node:20-alpine AS frontend-build
ARG NPM_REGISTRY=https://registry.npmmirror.com
WORKDIR /build
COPY vue-test-app/package*.json ./
RUN --mount=type=cache,target=/root/.npm \
    npm config set registry ${NPM_REGISTRY} && \
    npm ci --prefer-offline --no-audit --no-fund
COPY vue-test-app/ ./
RUN npm run build

FROM nginx:1.27-alpine
COPY --from=frontend-build /build/dist /usr/share/nginx/html
COPY deploy/nginx/nginx.conf /etc/nginx/templates/default.conf.template
