# Builds any of the Go commands: --build-arg CMD=webhook-sink (or webhook-dispatcher).
FROM golang:1.27.5 AS build
WORKDIR /src
COPY go.mod go.su[m] ./
RUN go mod download
COPY . .
ARG CMD
RUN CGO_ENABLED=0 go build -trimpath -o /out/app ./cmd/${CMD}

FROM gcr.io/distroless/static-debian13:nonroot
COPY --from=build /out/app /app
ENTRYPOINT ["/app"]
