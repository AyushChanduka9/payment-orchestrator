# Build context is the repository root (pnpm workspace).
FROM node:22-alpine AS build
RUN corepack enable
WORKDIR /app
COPY package.json pnpm-workspace.yaml pnpm-lock.yaml ./
COPY dashboard/package.json dashboard/
RUN pnpm install --frozen-lockfile --filter dashboard...
COPY dashboard dashboard
ENV STANDALONE=1 NEXT_TELEMETRY_DISABLED=1
RUN pnpm --filter dashboard build

# The standalone build brings the few packages it needs. The admin key is not in here: it is read
# from the environment when the container runs.
FROM node:22-alpine
WORKDIR /app
ENV NODE_ENV=production NEXT_TELEMETRY_DISABLED=1 PORT=3000 HOSTNAME=0.0.0.0
COPY --from=build /app/dashboard/.next/standalone ./
COPY --from=build /app/dashboard/.next/static dashboard/.next/static
USER node
CMD ["node", "dashboard/server.js"]
