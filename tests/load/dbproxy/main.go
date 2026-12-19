package main

import (
	"flag"
	"log"
	"net"
	"net/http"
	"time"
)

func main() {
	listen := flag.String("listen", "127.0.0.1:55432", "address the services connect to")
	target := flag.String("target", "127.0.0.1:55442", "the database server")
	admin := flag.String("admin", "127.0.0.1:55499", "admin address (delay, target, stats)")
	flag.Parse()
	p := New(*target)
	l, err := net.Listen("tcp", *listen)
	if err != nil {
		log.Fatal(err)
	}
	go p.Serve(l)
	srv := &http.Server{Addr: *admin, Handler: p.Admin(), ReadHeaderTimeout: 5 * time.Second}
	log.Fatal(srv.ListenAndServe())
}
