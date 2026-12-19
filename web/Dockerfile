# The console image: the Vite build, served by nginx, with /api and /auth proxied to the services.
#
#   docker build -t theharness/web:dev web/
#
# The app calls /api and /auth relatively, so nothing is baked in and the same image works in a kind
# cluster and in EKS.
FROM node:22-bookworm-slim AS build
WORKDIR /src
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
RUN npm run build

FROM nginx:1.29-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /src/dist /usr/share/nginx/html
EXPOSE 80
