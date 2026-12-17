FROM node:24-alpine@sha256:0b019592717d952c939500c73f855a8441f7b6d0b9ad4b4cdcaf086c7de477c4 AS build
WORKDIR /app
COPY package*.json .
RUN --mount=type=cache,target=/root/.npm,sharing=locked npm ci --ignore-scripts --no-audit
COPY index.html tsconfig.json vite.config.js ./
COPY src src
RUN npm run build

FROM nginx:stable-alpine@sha256:83cc137be6094da4a311e2882a048eb15d463ff06250f4c05dd611d27468bdce
RUN apk add --no-cache --upgrade busybox=1.37.0-r34 busybox-binsh=1.37.0-r34 ssl_client=1.37.0-r34 zlib=1.4-r0
COPY nginx.conf /etc/nginx/nginx.conf
COPY --from=build /app/dist /srv
USER nginx
ENTRYPOINT ["nginx", "-g", "daemon off;"]
