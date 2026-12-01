FROM golang:1.25-alpine AS build
WORKDIR /src
COPY go.* ./
RUN go mod download
COPY *.go ./
RUN CGO_ENABLED=0 go build -trimpath -o /relay .
FROM scratch
USER 65532:65532
COPY --from=build /relay /relay
EXPOSE 8080
ENTRYPOINT ["/relay"]
