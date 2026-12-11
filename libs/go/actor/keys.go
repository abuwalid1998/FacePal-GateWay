package actor

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/x509"
	"encoding/pem"
	"fmt"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/tenants"
	"github.com/jackc/pgx/v5/pgxpool"
)

// TenantKeys holds each bank's dashboard.actor_keys from the tenant files.
type TenantKeys map[string]map[string]*ecdsa.PublicKey

// KeysFromTenants parses every tenant's actor keys: PEM public keys on P-256 only.
func KeysFromTenants(ts []tenants.Tenant) (TenantKeys, error) {
	out := TenantKeys{}
	for _, t := range ts {
		for _, k := range t.Dashboard.ActorKeys {
			block, _ := pem.Decode([]byte(k.PEM))
			if block == nil || block.Type != "PUBLIC KEY" {
				return nil, fmt.Errorf("tenant %s: actor key %s is not a PEM public key", t.ID, k.Kid)
			}
			pub, err := x509.ParsePKIXPublicKey(block.Bytes)
			if err != nil {
				return nil, fmt.Errorf("tenant %s: actor key %s: %w", t.ID, k.Kid, err)
			}
			ec, ok := pub.(*ecdsa.PublicKey)
			if !ok || ec.Curve != elliptic.P256() {
				return nil, fmt.Errorf("tenant %s: actor key %s must be a P-256 key", t.ID, k.Kid)
			}
			if out[t.ID] == nil {
				out[t.ID] = map[string]*ecdsa.PublicKey{}
			}
			out[t.ID][k.Kid] = ec
		}
	}
	return out, nil
}

func (k TenantKeys) Key(tenant, kid string) (*ecdsa.PublicKey, bool) {
	key, ok := k[tenant][kid]
	return key, ok
}

// PgReplay keeps used jti values in PostgreSQL (YugabyteDB), shared by every replica.
type PgReplay struct {
	Pool *pgxpool.Pool
}

// Migrate creates the table. Each service that verifies headers has its own.
func (p PgReplay) Migrate(ctx context.Context) error {
	_, err := p.Pool.Exec(ctx, `CREATE TABLE IF NOT EXISTS actor_replay (
		jti TEXT PRIMARY KEY, expires_at TIMESTAMPTZ NOT NULL)`)
	return err
}

func (p PgReplay) Use(ctx context.Context, jti string, until time.Time) error {
	tag, err := p.Pool.Exec(ctx, `INSERT INTO actor_replay (jti, expires_at) VALUES ($1, $2) ON CONFLICT (jti) DO NOTHING`, jti, until)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return ErrReplay
	}
	return nil
}

// Sweep deletes expired entries; run it now and then.
func (p PgReplay) Sweep(ctx context.Context, now time.Time) error {
	_, err := p.Pool.Exec(ctx, `DELETE FROM actor_replay WHERE expires_at < $1`, now)
	return err
}
