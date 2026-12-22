# Build context is the repository root (pnpm workspace).
FROM node:22-alpine AS build
RUN corepack enable
WORKDIR /app
COPY package.json pnpm-workspace.yaml pnpm-lock.yaml ./
COPY simulator/package.json simulator/
RUN pnpm install --frozen-lockfile --filter simulator...
COPY simulator simulator
RUN pnpm --filter simulator build

FROM node:22-alpine
RUN corepack enable
WORKDIR /app
ENV NODE_ENV=production
COPY package.json pnpm-workspace.yaml pnpm-lock.yaml ./
COPY simulator/package.json simulator/
RUN pnpm install --frozen-lockfile --prod --filter simulator...
COPY --from=build /app/simulator/dist simulator/dist
COPY bench/scenarios bench/scenarios
USER node
WORKDIR /app/simulator
CMD ["node", "dist/index.js"]
