# syntax=docker/dockerfile:1
# 网站和全部桌面共用的入口，由 compose.admin.yaml 构建和启动
FROM nginx:1.30-alpine
RUN apk add --no-cache openssl
COPY nginx.conf /etc/nginx/nginx.conf
COPY desktop.inc /etc/nginx/desktop.inc
COPY unavailable.html stopped.html /usr/share/nginx/html/
COPY --chmod=755 certificate.sh /docker-entrypoint.d/10-certificate.sh
EXPOSE 80
