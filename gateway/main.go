package main

import (
	_ "embed"
	"log"
	"net/http"
	"os"
	"strconv"
	"time"

	"github.com/gomodule/redigo/redis"
)

//go:embed bucket.lua
var bucket string

func setting(key, fallback string) string {
	if value := os.Getenv(key); value != "" {
		return value
	}
	return fallback
}

func number(key string, fallback, minimum int) int {
	value, err := strconv.Atoi(setting(key, strconv.Itoa(fallback)))
	if err != nil || value < minimum {
		log.Fatalf("invalid %s", key)
	}
	return value
}

func main() {
	addr := setting("GATE_REDIS_ADDR", "127.0.0.1:6379")
	db := number("GATE_REDIS_DB", 0, 0)
	maxRate := number("GATE_MAX_RPS", 300, 1)
	stopAt := number("GATE_PENDING_TARGET", 32, 1)
	burst := number("GATE_BURST", 8, 1)
	pool := &redis.Pool{
		MaxIdle: 16, MaxActive: 128, IdleTimeout: time.Minute,
		Dial: func() (redis.Conn, error) {
			return redis.Dial("tcp", addr, redis.DialPassword(os.Getenv("GATE_REDIS_PASSWORD")),
				redis.DialDatabase(db), redis.DialConnectTimeout(200*time.Millisecond),
				redis.DialReadTimeout(200*time.Millisecond), redis.DialWriteTimeout(200*time.Millisecond))
		},
	}
	script := redis.NewScript(2, bucket)
	http.HandleFunc("/check", func(w http.ResponseWriter, r *http.Request) {
		conn := pool.Get()
		defer conn.Close()
		allowed, err := redis.Int(script.Do(conn, "seckill:v2:pending", "seckill:gateway:bucket", maxRate, stopAt, burst))
		if err != nil {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		// The Nginx access phase understands 2xx and 403. Nginx maps a denied check to HTTP 429.
		if allowed == 0 {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	})
	server := &http.Server{Addr: setting("GATE_LISTEN", "127.0.0.1:8094"), ReadHeaderTimeout: 2 * time.Second}
	log.Fatal(server.ListenAndServe())
}
