# Multi-stage build for React frontend

# Build stage
FROM node:20-alpine AS builder

WORKDIR /app

RUN sed -i 's/dl-cdn.alpinelinux.org/repo.huaweicloud.com/g' /etc/apk/repositories

# Copy package files
COPY package*.json ./

# Install dependencies
RUN npm ci --registry=https://repo.huaweicloud.com/repository/npm/

# Copy source code
COPY . .

# Build the application
RUN npm run build

# Production stage
FROM nginx:alpine

RUN sed -i 's/dl-cdn.alpinelinux.org/repo.huaweicloud.com/g' /etc/apk/repositories

# Copy built assets from builder stage
COPY --from=builder /app/dist /usr/share/nginx/html

# Copy nginx configuration
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY nginx-tls.conf /etc/nginx/nginx-tls.conf.template

# Runtime env replacement before nginx starts
COPY docker-entrypoint.d/99-runtime-env.sh /docker-entrypoint.d/99-runtime-env.sh
RUN sed -i 's/\r$//' /docker-entrypoint.d/99-runtime-env.sh \
    && chmod +x /docker-entrypoint.d/99-runtime-env.sh

# Expose the default HTTP port and the optional HTTPS port. The HTTPS port is
# published by Compose only when FRONTEND_TLS_ENABLED=true.
EXPOSE 80 443

# Start nginx
CMD ["nginx", "-g", "daemon off;"]
