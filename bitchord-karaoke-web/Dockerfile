# Stage 1: Build React client & compile Fastify TypeScript server
FROM node:22-alpine AS builder
WORKDIR /app

COPY package.json package-lock.json ./
COPY server/package.json ./server/
COPY client/package.json ./client/
RUN --mount=type=cache,target=/root/.npm npm ci

COPY server ./server
COPY client ./client
RUN npm run build

# Stage 2: Slim runtime image
FROM node:22-alpine
WORKDIR /app
ENV NODE_ENV=production \
    PORT=8766 \
    HOST=0.0.0.0 \
    DATA_DIR=/app/data

COPY package.json package-lock.json ./
COPY server/package.json ./server/
COPY client/package.json ./client/
# The npm cache mount keeps /root/.npm out of the final image layer
# (previously ~280MB of cache was baked into the runtime image).
RUN --mount=type=cache,target=/root/.npm npm ci --omit=dev --workspace=server

COPY --from=builder /app/server/dist ./server/dist
COPY --from=builder /app/client/dist ./client/dist
RUN mkdir -p /app/data

EXPOSE 8766

HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
    CMD wget -qO- http://localhost:${PORT:-8766}/api/health || exit 1

CMD ["node", "server/dist/index.js"]
