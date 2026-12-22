FROM golang:1.27-alpine AS build
WORKDIR /src
COPY . .
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /gate .

FROM alpine:3.22
RUN adduser -D -u 10001 gate && mkdir /data && chown gate /data
COPY --from=build /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/
COPY --from=build /gate /usr/local/bin/gate
USER gate
VOLUME /data
HEALTHCHECK --interval=15s --timeout=4s CMD ["gate", "health"]
ENTRYPOINT ["gate"]
CMD ["serve"]
