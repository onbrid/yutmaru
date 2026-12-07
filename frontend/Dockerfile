FROM node:22-alpine AS build

WORKDIR /workspace

COPY frontend/package.json frontend/package-lock.json frontend/
WORKDIR /workspace/frontend
RUN npm ci

WORKDIR /workspace
COPY frontend/angular.json frontend/angular.json
COPY frontend/tsconfig.json frontend/tsconfig.json
COPY frontend/tsconfig.app.json frontend/tsconfig.app.json
COPY frontend/src frontend/src
COPY shared shared

WORKDIR /workspace/frontend
RUN npm run build -- --configuration production

FROM nginx:alpine AS runtime

COPY frontend/nginx.conf /etc/nginx/conf.d/default.conf
COPY frontend/docker-entrypoint.d/30-runtime-config.sh /docker-entrypoint.d/30-runtime-config.sh
RUN chmod +x /docker-entrypoint.d/30-runtime-config.sh
COPY --from=build /workspace/frontend/dist/yutmaru/browser /usr/share/nginx/html

EXPOSE 80

CMD ["nginx", "-g", "daemon off;"]
