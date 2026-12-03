package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"math"
	"net"
	"net/http"
	"os"
	"sort"
	"sync"
	"time"
)

type sample struct {
	kind                      string
	state                     string
	status                    int
	scheduled, sent, received time.Time
}

type latencies struct {
	P50 float64 `json:"p50_ms"`
	P95 float64 `json:"p95_ms"`
	P99 float64 `json:"p99_ms"`
}

func percentiles(values []float64) latencies {
	if len(values) == 0 {
		return latencies{}
	}
	sort.Float64s(values)
	p := func(q float64) float64 { return values[int(math.Ceil(float64(len(values))*q))-1] }
	round := func(x float64) float64 { return math.Round(x*1000) / 1000 }
	return latencies{round(p(.50)), round(p(.95)), round(p(.99))}
}

func hit(client *http.Client, url string, user int, scheduled time.Time) sample {
	out := sample{kind: "transport_error", scheduled: scheduled, sent: time.Now()}
	req, _ := http.NewRequest(http.MethodPost, url, nil)
	req.Header.Set("Authorization", fmt.Sprintf("login:token:20261130-0000-4000-8000-%012x", user))
	resp, err := client.Do(req)
	if err != nil {
		out.received = time.Now()
		return out
	}
	body, err := io.ReadAll(resp.Body)
	resp.Body.Close()
	out.received = time.Now()
	out.status = resp.StatusCode
	if err != nil {
		return out
	}
	if resp.StatusCode != 200 {
		out.kind = fmt.Sprintf("http_%d", resp.StatusCode)
		return out
	}
	var result struct {
		Success bool
		Data    struct {
			OrderID string `json:"orderId"`
			Reason  string `json:"reason"`
			State   string `json:"state"`
		}
		ErrorMsg string
	}
	if json.Unmarshal(body, &result) != nil {
		out.kind = "invalid_body"
	} else if result.Success && result.Data.OrderID != "" &&
		(result.Data.State == "PROCESSING" || result.Data.State == "SUCCESS") {
		out.kind = "accepted"
		out.state = result.Data.State
	} else if !result.Success && result.Data.Reason == "BUSY" {
		out.kind = "busy"
	} else {
		out.kind = fmt.Sprintf("other_business:%s:%s", result.Data.State, result.ErrorMsg)
	}
	return out
}

func main() {
	rate := flag.Int("rate", 0, "scheduled requests per second")
	seconds := flag.Int("seconds", 0, "measurement window in whole seconds")
	voucher := flag.Int("voucher", 0, "voucher id in the isolated stack")
	concurrency := flag.Int("concurrency", 256, "maximum in-flight HTTP requests")
	flag.Parse()
	if *rate <= 0 || *seconds <= 0 || *voucher <= 0 || *concurrency <= 0 || *rate > 10000 || *seconds > 120 {
		flag.Usage()
		os.Exit(2)
	}

	numRequests := *rate * *seconds
	url := fmt.Sprintf("http://127.0.0.1:18180/api/voucher-order/seckill/%d", *voucher)
	dialer := &net.Dialer{Timeout: 2 * time.Second, KeepAlive: 30 * time.Second}
	client := &http.Client{
		Timeout: 5 * time.Second,
		Transport: &http.Transport{
			DialContext: dialer.DialContext, MaxIdleConns: *concurrency,
			MaxIdleConnsPerHost: *concurrency, MaxConnsPerHost: *concurrency,
			IdleConnTimeout: 30 * time.Second,
		},
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	defer client.CloseIdleConnections()

	results := make([]sample, numRequests)
	slots := make(chan struct{}, *concurrency)
	var requests sync.WaitGroup
	drops := 0
	peakConcurrency := 0
	start := time.Now()
	end := start.Add(time.Duration(*seconds) * time.Second)
	tick := 5 * time.Millisecond
	for next := 0; next < numRequests; {
		// Schedule against a fixed clock, with one small dispatch batch per tick.
		// Bursts caused by scheduler stalls are visible in the dispatch-lag percentile.
		scheduled := start.Add(time.Duration(next) * time.Second / time.Duration(*rate))
		now := time.Now()
		if now.Before(scheduled) {
			time.Sleep(tick)
			now = time.Now()
		}
		if now.After(end) && scheduled.Before(end.Add(-2*tick)) {
			drops += numRequests - next
			break
		}
		for next < numRequests && !scheduled.After(now) {
			select {
			case slots <- struct{}{}:
				if len(slots) > peakConcurrency {
					peakConcurrency = len(slots)
				}
				requests.Add(1)
				go func(i int, at time.Time) {
					defer requests.Done()
					defer func() { <-slots }()
					results[i] = hit(client, url, i+1, at)
				}(next, scheduled)
			default:
				drops++
			}
			next++
			scheduled = start.Add(time.Duration(next) * time.Second / time.Duration(*rate))
		}
	}
	requests.Wait()

	counts := map[string]int{}
	receivedInWindow := map[string]int{}
	statusCodes := map[int]int{}
	acceptedStates := map[string]int{}
	responseTimes := map[string][]float64{}
	fullTimes := []float64{}
	dispatchLag := []float64{}
	perSecond := make([]map[string]int, *seconds)
	for i := range perSecond {
		perSecond[i] = map[string]int{}
	}
	last := end
	for _, result := range results {
		if result.kind == "" {
			continue
		}
		counts[result.kind]++
		if result.state != "" {
			acceptedStates[result.state]++
		}
		if result.status != 0 {
			statusCodes[result.status]++
			if result.received.Before(end) && result.kind != "transport_error" {
				receivedInWindow[result.kind]++
				perSecond[int(result.received.Sub(start)/time.Second)][result.kind]++
			}
		}
		if result.received.After(last) {
			last = result.received
		}
		lag := float64(result.sent.Sub(result.scheduled).Microseconds()) / 1000
		dispatchLag = append(dispatchLag, lag)
		if result.kind != "transport_error" && result.status != 0 {
			ms := float64(result.received.Sub(result.sent).Microseconds()) / 1000
			responseTimes[result.kind] = append(responseTimes[result.kind], ms)
			fullTimes = append(fullTimes, ms)
		}
	}
	byKind := map[string]latencies{}
	for kind, values := range responseTimes {
		byKind[kind] = percentiles(values)
	}
	nHTTP := 0
	for _, count := range receivedInWindow {
		nHTTP += count
	}
	result := map[string]any{
		"offered_qps": *rate, "window_seconds": *seconds, "scheduled": numRequests, "dispatched": numRequests - drops,
		"generator_dropped": drops, "counts": counts, "http_status": statusCodes,
		"received_within_window": receivedInWindow, "per_second": perSecond,
		"accepted_states": acceptedStates, "response_qps_in_window": float64(nHTTP) / float64(*seconds),
		"accepted_qps_in_window":                  float64(receivedInWindow["accepted"]) / float64(*seconds),
		"seen_wall_seconds_through_last_response": last.Sub(start).Seconds(), "peak_client_inflight": peakConcurrency,
		"http_latency": percentiles(fullTimes), "http_latency_by_outcome": byKind, "dispatch_lag": percentiles(dispatchLag),
		"started_utc": start.UTC().Format(time.RFC3339Nano), "voucher_id": *voucher,
	}
	if err := json.NewEncoder(os.Stdout).Encode(result); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
