FROM nginx:1.28-alpine
COPY infra/app/default.conf /etc/nginx/conf.d/default.conf
COPY client/dist/ /usr/share/nginx/html/
