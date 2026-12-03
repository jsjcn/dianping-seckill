FROM golang:1.26.11-bookworm AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY main.go bucket.lua ./
RUN CGO_ENABLED=0 go build -trimpath -o /gate .

FROM scratch
COPY --from=build /gate /gate
USER 10001:10001
ENV GATE_LISTEN=:8094
ENTRYPOINT ["/gate"]
