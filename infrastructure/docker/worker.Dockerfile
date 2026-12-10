# syntax=docker/dockerfile:1
# Shared image for the Node workers. Build context: repository root.
#   WORKSPACE      ai-engine | automation-engine
#   RUNTIME_IMAGE  node:26-alpine (ai) | mcr.microsoft.com/playwright:v1.65.2-noble (automation: ships Chromium)
#   RUN_AS         node (node images) | pwuser (Playwright image)
ARG RUNTIME_IMAGE=node:26-alpine

# Compile TypeScript (dev dependencies included).
FROM node:26-alpine AS build
ARG WORKSPACE
WORKDIR /app
COPY package.json package-lock.json tsconfig.base.json ./
COPY packages/contracts packages/contracts
COPY packages/worker-runtime packages/worker-runtime
COPY ${WORKSPACE} ${WORKSPACE}
RUN npm ci --no-audit --no-fund -w @qai/contracts -w @qai/worker-runtime -w ${WORKSPACE} \
    && npm run build -w @qai/contracts -w @qai/worker-runtime -w ${WORKSPACE}

# Production dependencies only, from the committed lock file.
FROM node:26-alpine AS deps
ARG WORKSPACE
WORKDIR /app
COPY package.json package-lock.json ./
COPY packages/contracts/package.json packages/contracts/
COPY packages/worker-runtime/package.json packages/worker-runtime/
COPY ${WORKSPACE}/package.json ${WORKSPACE}/
RUN npm ci --omit=dev --ignore-scripts --no-audit --no-fund -w @qai/contracts -w @qai/worker-runtime -w ${WORKSPACE}

FROM ${RUNTIME_IMAGE}
ARG WORKSPACE
ARG RUN_AS=node
ENV NODE_ENV=production QAI_SERVICE=${WORKSPACE}
WORKDIR /app
COPY --from=deps /app/package.json ./
COPY --from=deps /app/node_modules node_modules
COPY --from=deps /app/packages packages
COPY --from=build /app/packages/contracts/dist packages/contracts/dist
COPY --from=build /app/packages/contracts/schemas packages/contracts/schemas
COPY --from=build /app/packages/worker-runtime/dist packages/worker-runtime/dist
COPY --from=deps /app/${WORKSPACE}/package.json ${WORKSPACE}/
COPY --from=build /app/${WORKSPACE}/dist ${WORKSPACE}/dist
USER ${RUN_AS}
# exec replaces the shell, so node itself receives SIGTERM and shuts down gracefully.
CMD ["sh", "-c", "exec node \"/app/$QAI_SERVICE/dist/main.js\""]
