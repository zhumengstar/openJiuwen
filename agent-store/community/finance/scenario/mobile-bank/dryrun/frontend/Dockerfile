# 基于 nginx:alpine 的前端镜像（HTTP-only）
FROM nginx:alpine

LABEL maintainer="openJiuwen"

# 删除 nginx 默认配置和静态资源
RUN rm -rf /usr/share/nginx/html/* && rm -rf /etc/nginx/conf.d/default.conf

# nginx 配置运行时通过 -v 挂载（deploy.sh 用 .env 替换占位符后挂载到
# /etc/nginx/conf.d/default.conf），不在此 COPY，避免占位符未替换导致启动失败

# 静态资源同样运行时通过 -v 挂载宿主机 html 目录

EXPOSE 80

CMD ["nginx", "-g", "daemon off;"]
