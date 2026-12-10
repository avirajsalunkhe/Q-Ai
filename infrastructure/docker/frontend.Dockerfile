# syntax=docker/dockerfile:1
# Build context: repository root.
FROM node:26-alpine AS build
WORKDIR /app
COPY package.json package-lock.json tsconfig.base.json ./
COPY frontend frontend
RUN npm ci --no-audit --no-fund -w @qai/frontend && npm run build -w @qai/frontend

FROM nginx:1.30.9-alpine
COPY infrastructure/nginx/nginx.conf /etc/nginx/conf.d/default.conf
COPY infrastructure/nginx/security-headers.conf infrastructure/nginx/qai-locations.conf /etc/nginx/qai/
COPY --from=build /app/frontend/dist /usr/share/nginx/html
EXPOSE 80
