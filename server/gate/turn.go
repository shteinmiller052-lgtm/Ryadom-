package main

import (
	"crypto/hmac"
	"crypto/sha1"
	"encoding/base64"
	"fmt"
	"time"
)

type ICEServer struct {
	URLs       []string `json:"urls"`
	Username   string   `json:"username,omitempty"`
	Credential string   `json:"credential,omitempty"`
}

// turnServers выдаёт временный пароль по схеме TURN REST (use-auth-secret в coturn).
func turnServers(c Config, account string, now time.Time) []ICEServer {
	// Квота coturn считается по имени, поэтому у каждого человека оно своё.
	user := fmt.Sprintf("%d:%s", now.Add(c.TURNTTL).Unix(), account)
	mac := hmac.New(sha1.New, []byte(c.TURNSecret))
	mac.Write([]byte(user))
	h := c.TURNHost
	urls := []string{"turn:" + h + ":3478?transport=udp", "turn:" + h + ":3478?transport=tcp", "turns:" + h + ":5349?transport=tcp"}
	if c.TURNTLS443 {
		urls = append(urls, "turns:"+h+":443?transport=tcp")
	}
	return []ICEServer{{URLs: []string{"stun:" + h + ":3478"}},
		{URLs: urls, Username: user, Credential: base64.StdEncoding.EncodeToString(mac.Sum(nil))}}
}
