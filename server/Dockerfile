# syntax=docker/dockerfile:1
FROM golang:1.27-alpine3.24 AS build
WORKDIR /src
ENV CGO_ENABLED=0 GOTOOLCHAIN=local
COPY go.mod go.sum ./
RUN go mod download
COPY *.go ./
RUN go build -trimpath -ldflags="-s -w" -o /out/snapcrack-server .

FROM alpine:3.24
RUN apk add --no-cache ca-certificates \
    && adduser -D -H -u 10001 snapcrack \
    && mkdir /data && chown snapcrack /data
COPY --from=build /out/snapcrack-server /usr/local/bin/snapcrack-server
USER snapcrack
VOLUME /data
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=3s --start-period=5s \
    CMD wget -qO- http://127.0.0.1:8080/healthz > /dev/null || exit 1
ENTRYPOINT ["snapcrack-server"]
