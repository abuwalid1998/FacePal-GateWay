# Every server the Windows scripts can prepare, start and check (ADR-0064). Read by FacePal.psm1.
# Ports are tests/e2e/run.sh's, so a prepared machine and an e2e run agree (tests/scripts checks it).
#
#   Kind        kotlin (Gradle bootJar, java -jar) | go (go build) | python | web | connector
#   Path        the server's folder, from the repository root
#   Package     go: the package to build; kotlin: the Gradle project
#   Port        API port; ManagementPort: health and metrics (0: none)
#   Health      the readiness path on the management port (or the API port when ManagementPort is 0)
#   Database    its own database (created by prepare), or ''
#   Needs       services that must answer first: postgres, redis, vault, opa, kafka
#   Tools       tools.psd1 names it needs to build and run
#   Secrets     throwaway files made once in .local/secrets (never printed); DevSecrets come
#               from the local stack (-FetchDevSecrets) or are made when the stack is not used
#   Env         local settings; {{root}}, {{local}}, {{secrets}}, {{server}} (its .local folder),
#               {{jdbc}}, {{pgurl}}, {{dbuser}}, {{softhsm_lib}} and {{url:<server>}} are filled in
#   Files       files written to the server's .local folder, with the same placeholders
#   Notes       printed at the end of prepare
@{
    Common = @{
        kotlin = @{
            DB_URL                    = '{{jdbc}}'
            DB_USERNAME               = '{{dbuser}}'
            FACEPAL_CELL              = 'cell-01'
            FACEPAL_TENANTS_DIR       = '{{root}}/tenants'
            MANAGEMENT_TRACING_ENABLED = 'false'
        }
        go = @{
            DATABASE_URL        = '{{pgurl}}'
            DB_USERNAME         = '{{dbuser}}'
            DB_CREDENTIALS_FILE = '{{local}}/none'
            FACEPAL_CELL        = 'cell-01'
            FACEPAL_TENANTS_DIR = '{{root}}/tenants'
        }
    }

    Servers = @(
        # ---- payment services (Kotlin) -------------------------------------------------------
        @{ Name = 'fpid-vault'; Kind = 'kotlin'; Path = 'services/fpid-vault'; Package = ':services:fpid-vault';
           Port = 8095; ManagementPort = 9095; Health = '/actuator/health/readiness'; Database = 'fpid_vault';
           Needs = @('postgres', 'vault'); Tools = @('java'); Secrets = @(); DevSecrets = @('vault-token');
           Env = @{ VAULT_ADDR = 'http://127.0.0.1:8200'; VAULT_TOKEN_FILE = '{{secrets}}/vault-token';
                    ATTESTATION_ALLOW_SANDBOX = 'true'; TRUST_ENGINE_URL = '{{url:trust-engine}}';
                    TOKEN_SERVICE_URL = '{{url:token-service}}' };
           Files = @{}; Notes = @('Sandbox attestation is allowed here only; production refuses it.') }

        @{ Name = 'trust-engine'; Kind = 'kotlin'; Path = 'services/trust-engine'; Package = ':services:trust-engine';
           Port = 8096; ManagementPort = 9096; Health = '/actuator/health/readiness'; Database = '';
           Needs = @('redis'); Tools = @('java'); Secrets = @(); DevSecrets = @();
           Env = @{ REDIS_HOST = '127.0.0.1'; REDIS_PORT = '6379'; FPID_VAULT_URL = '{{url:fpid-vault}}' };
           Files = @{}; Notes = @() }

        @{ Name = 'payment-request'; Kind = 'kotlin'; Path = 'services/payment-request'; Package = ':services:payment-request';
           Port = 8097; ManagementPort = 9097; Health = '/actuator/health/readiness'; Database = 'payment_request';
           Needs = @('postgres'); Tools = @('java'); Secrets = @(); DevSecrets = @('softhsm-pin');
           Env = @{ MERCHANTS_FILE = '{{root}}/sim/seed/data/merchants.yaml'; SIGNING_PROVIDER = 'pkcs11';
                    PKCS11_LIBRARY = '{{softhsm_lib}}'; PKCS11_PIN_FILE = '{{secrets}}/softhsm-pin';
                    LINK_KEY_CREATE = 'true'; LINK_BASE = 'https://pay.sandbox.facepal.example';
                    RISK_ENGINE_URL = '{{url:risk-engine}}'; TRANSACTION_ENGINE_URL = '{{url:transaction-engine}}';
                    TRUST_ENGINE_URL = '{{url:trust-engine}}' };
           Files = @{}; Notes = @('Signs payment links with a key in SoftHSM: set SOFTHSM_LIB to softhsm2-x64.dll and initialise a token (docs/runbooks or tests/e2e/run.sh).') }

        @{ Name = 'transaction-engine'; Kind = 'kotlin'; Path = 'services/transaction-engine'; Package = ':services:transaction-engine';
           Port = 8098; ManagementPort = 9098; Health = '/actuator/health/readiness'; Database = 'transaction_engine';
           Needs = @('postgres', 'vault'); Tools = @('java'); Secrets = @(); DevSecrets = @('vault-token', 'softhsm-pin');
           Env = @{ BANK_MODE = 'sim'; BANK_URL = 'http://127.0.0.1:8091'; BANK_HEALTH_URL = 'http://127.0.0.1:9091/healthz';
                    BANK_CALLBACK_URL = 'http://127.0.0.1:8098/internal/v1/bank-results';
                    FEE_PLANS_FILE = '{{root}}/platform/billing/fee-plans.yaml'; MERCHANTS_FILE = '{{root}}/sim/seed/data/merchants.yaml';
                    VAULT_ADDR = 'http://127.0.0.1:8200'; VAULT_TOKEN_FILE = '{{secrets}}/vault-token';
                    PKCS11_LIBRARY = '{{softhsm_lib}}'; PKCS11_PIN_FILE = '{{secrets}}/softhsm-pin'; INSTRUCTION_KEY_CREATE = 'true';
                    MERCHANT_API_URL = '{{url:merchant-api}}'; TOKEN_SERVICE_URL = '{{url:token-service}}';
                    TRUST_ENGINE_URL = '{{url:trust-engine}}' };
           Files = @{}; Notes = @('BANK_MODE=sim talks to bank-sim; the connector path (BANK_MODE=connector) needs mTLS certificates, as tests/e2e/run.sh makes them.',
                                  'Red zone: the state machine (state/Transitions.kt) is never changed by these scripts.') }

        @{ Name = 'merchant-api'; Kind = 'kotlin'; Path = 'services/merchant-api'; Package = ':services:merchant-api';
           Port = 8099; ManagementPort = 9099; Health = '/actuator/health/readiness'; Database = 'merchant_api';
           Needs = @('postgres'); Tools = @('java'); Secrets = @(); DevSecrets = @();
           Env = @{ SEED_MERCHANTS_FILE = '{{root}}/sim/seed/data/merchants.yaml'; WEBHOOKS_ALLOW_LOCAL = 'true';
                    NOTIFICATIONS_URL = '{{url:notifications}}'; PAYMENT_REQUEST_URL = '{{url:payment-request}}';
                    TRANSACTION_ENGINE_URL = '{{url:transaction-engine}}' };
           Files = @{}; Notes = @('WEBHOOKS_ALLOW_LOCAL lets webhooks go to 127.0.0.1; production refuses it.') }

        @{ Name = 'risk-engine'; Kind = 'kotlin'; Path = 'services/risk-engine'; Package = ':services:risk-engine';
           Port = 8100; ManagementPort = 9100; Health = '/actuator/health/readiness'; Database = 'risk_engine';
           Needs = @('postgres', 'redis'); Tools = @('java'); Secrets = @(); DevSecrets = @();
           Env = @{ REDIS_HOST = '127.0.0.1'; REDIS_PORT = '6379'; RISK_FEATURES_FILE = '{{root}}/ml/features/features.yaml';
                    RISK_MODEL_URL = '{{url:risk-model}}' };
           Files = @{}; Notes = @('Prepare and start risk-model first, or leave RISK_MODEL_URL empty for rules only.') }

        @{ Name = 'dashboard-bff'; Kind = 'kotlin'; Path = 'services/dashboard-bff'; Package = ':services:dashboard-bff';
           Port = 8104; ManagementPort = 9104; Health = '/actuator/health/readiness'; Database = 'dashboard_bff';
           Needs = @('postgres', 'vault', 'opa'); Tools = @('java', 'opa'); Secrets = @('oidc-client-secret', 'keycloak-admin-secret', 'gateway-client-secret');
           DevSecrets = @('vault-token');
           Env = @{ DASHBOARD_PUBLIC_URL = 'http://127.0.0.1:8104'; DASHBOARD_SECURE_COOKIES = 'false'; DASHBOARD_TENANT = 'sbkb';
                    DASHBOARD_STATIC_DIR = '{{root}}/web/dashboard/dist';
                    OIDC_ISSUER = 'http://127.0.0.1:8105/realms/bank-sbkb'; OIDC_CLIENT_SECRET_FILE = '{{secrets}}/oidc-client-secret';
                    KEYCLOAK_URL = 'http://127.0.0.1:8105'; KEYCLOAK_REALM = 'bank-sbkb'; KEYCLOAK_ADMIN_SECRET_FILE = '{{secrets}}/keycloak-admin-secret';
                    GATEWAY_URL = 'http://127.0.0.1:8106/v1'; GATEWAY_CLIENT_ID = 'sbkb-dashboard';
                    GATEWAY_CLIENT_SECRET_FILE = '{{secrets}}/gateway-client-secret';
                    GATEWAY_TOKEN_URL = 'http://127.0.0.1:8105/realms/facepal-clients/protocol/openid-connect/token';
                    OPA_URL = 'http://127.0.0.1:8181'; TRANSIT_KEY = 'dashboard-bff-sbkb';
                    VAULT_ADDR = 'http://127.0.0.1:8200'; VAULT_TOKEN_FILE = '{{secrets}}/vault-token' };
           Files = @{}; Notes = @('Sign-in comes from signin-sim (prepare it too: it shares the client secrets).',
                                  'Run OPA with the policy: opa run --server --addr 127.0.0.1:8181 services/dashboard-bff/policy',
                                  'The pages come from dashboard-web (prepare-dashboard-web builds them).') }

        @{ Name = 'reconciliation'; Kind = 'kotlin'; Path = 'services/reconciliation'; Package = ':services:reconciliation';
           Port = 8107; ManagementPort = 9107; Health = '/actuator/health/readiness'; Database = 'reconciliation';
           Needs = @('postgres'); Tools = @('java'); Secrets = @(); DevSecrets = @();
           Env = @{ TRANSACTION_ENGINE_URL = '{{url:transaction-engine}}'; TOKEN_SERVICE_URL = '{{url:token-service}}' };
           Files = @{}; Notes = @('Reports from the lakehouse (RP-08, RP-19, RP-21 to 24) answer 503 locally: run make reports for the dbt models.') }

        # ---- Go services ---------------------------------------------------------------------
        @{ Name = 'notifications'; Kind = 'go'; Path = 'services/notifications'; Package = './services/notifications';
           Port = 8094; ManagementPort = 9094; Health = '/readyz'; Database = 'notifications';
           Needs = @('postgres', 'vault'); Tools = @('go'); Secrets = @(); DevSecrets = @('vault-token');
           Env = @{ VAULT_ADDR = 'http://127.0.0.1:8200'; VAULT_TOKEN_FILE = '{{secrets}}/vault-token'; WEBHOOKS_ALLOW_LOCAL = 'true' };
           Files = @{}; Notes = @('Push delivery needs FCM and APNs test keys; tests/e2e/run.sh makes them for the push simulator.') }

        @{ Name = 'token-service'; Kind = 'go'; Path = 'services/token-service'; Package = './services/token-service';
           Port = 8103; ManagementPort = 9103; Health = '/readyz'; Database = 'token_service';
           Needs = @('postgres', 'vault'); Tools = @('go'); Secrets = @(); DevSecrets = @('vault-token');
           Env = @{ VAULT_ADDR = 'http://127.0.0.1:8200'; VAULT_TOKEN_FILE = '{{secrets}}/vault-token';
                    VTS_BASE_URL = 'http://127.0.0.1:8102'; MDES_BASE_URL = 'http://127.0.0.1:8102';
                    TENANTS_DIR = '{{root}}/tenants' };
           Files = @{}; Notes = @('PCI segment: card numbers never reach it, only token references (CLAUDE.md).',
                                  'The card scheme keys (VTS, MDES) are made by tests/e2e/run.sh for the cards simulator.') }

        @{ Name = 'gateway-api'; Kind = 'go'; Path = 'services/gateway-api'; Package = './services/gateway-api';
           Port = 8106; ManagementPort = 9106; Health = '/readyz'; Database = 'gateway_api';
           Needs = @('postgres'); Tools = @('go'); Secrets = @(); DevSecrets = @();
           Env = @{ UPSTREAM_URL = 'https://{service}:8080' };
           Files = @{}; Notes = @('Red zone (security lead). Upstreams are named by service; locally the e2e harness routes them through the cell router.') }

        @{ Name = 'cell-router'; Kind = 'go'; Path = 'services/cell-router'; Package = './services/cell-router';
           Port = 8447; ManagementPort = 9447; Health = '/readyz'; Database = '';
           Needs = @(); Tools = @('go'); Secrets = @(); DevSecrets = @();
           Env = @{ TENANTS_DIR = '{{root}}/tenants'; CONTRACTS_DIR = '{{root}}/contracts/openapi';
                    OAUTH_JWKS_URL = 'http://127.0.0.1:8105/realms/facepal-clients/protocol/openid-connect/certs';
                    OAUTH_ISSUER = 'http://127.0.0.1:8105/realms/facepal-clients';
                    CELL_URLS = 'cell-01=http://127.0.0.1:8098'; ATTESTATION_MODE = 'device';
                    DEVICE_DIRECTORY_URLS = 'cell-01={{url:fpid-vault}}' };
           Files = @{}; Notes = @('Tokens come from signin-sim.') }

        # ---- the risk model server (Python) --------------------------------------------------
        @{ Name = 'risk-model'; Kind = 'python'; Path = 'ml/risk'; Package = 'facepal_risk';
           Port = 8101; ManagementPort = 0; Health = '/v2/health/ready'; Database = '';
           Needs = @(); Tools = @('python'); Secrets = @(); DevSecrets = @();
           Env = @{ PYTHONPATH = '{{root}}/ml/risk' };
           Files = @{}; Notes = @('A small fixture model is trained into .local\servers\risk-model\model (tests/e2e/risk_model.py).') }

        # ---- simulators (Go) -----------------------------------------------------------------
        @{ Name = 'bank-sim'; Kind = 'go'; Path = 'sim/bank'; Package = './sim/bank/cmd/bank';
           Port = 8091; ManagementPort = 9091; Health = '/healthz'; Database = '';
           Needs = @(); Tools = @('go'); Secrets = @(); DevSecrets = @();
           Env = @{ FACEPAL_ROOT = '{{root}}'; IBURAQ_URL = 'http://127.0.0.1:8092'; FACEPAL_LIMIT = '500.00' };
           Files = @{}; Notes = @('Synthetic accounts only (sim/README.md).') }

        @{ Name = 'iburaq-sim'; Kind = 'go'; Path = 'sim/iburaq'; Package = './sim/iburaq/cmd/iburaq';
           Port = 8092; ManagementPort = 9092; Health = '/healthz'; Database = '';
           Needs = @(); Tools = @('go'); Secrets = @(); DevSecrets = @();
           Env = @{ DEFAULT_CALLBACK = 'http://127.0.0.1:8091/iburaq/pacs.002'; RECON_DIR = '{{server}}/recon' };
           Files = @{}; Notes = @() }

        @{ Name = 'signin-sim'; Kind = 'go'; Path = 'sim/signin'; Package = './sim/signin/cmd/signin';
           Port = 8105; ManagementPort = 9105; Health = '/readyz'; Database = '';
           Needs = @(); Tools = @('go'); Secrets = @('oidc-client-secret', 'keycloak-admin-secret', 'gateway-client-secret'); DevSecrets = @();
           Env = @{ CLIENTS_FILE = '{{server}}/clients.json' };
           Files = @{ 'clients.json' = '[{"id": "dashboard-bff", "secret_file": "{{secrets}}/oidc-client-secret", "redirect_uris": ["http://127.0.0.1:8104/auth/callback"]},
 {"id": "dashboard-bff-admin", "secret_file": "{{secrets}}/keycloak-admin-secret"},
 {"id": "sbkb-dashboard", "secret_file": "{{secrets}}/gateway-client-secret", "audience": "facepal-api"}]
' };
           Notes = @('Plays the bank''s Keycloak realm and FacePal''s client realm for the dashboard.') }

        # ---- web and bank side ---------------------------------------------------------------
        @{ Name = 'dashboard-web'; Kind = 'web'; Path = 'web/dashboard'; Package = '';
           Port = 0; ManagementPort = 0; Health = ''; Database = '';
           Needs = @(); Tools = @('node'); Secrets = @(); DevSecrets = @();
           Env = @{}; Files = @{}; Notes = @('Built into web\dashboard\dist; dashboard-bff serves it (DASHBOARD_STATIC_DIR).') }

        @{ Name = 'connector'; Kind = 'connector'; Path = 'connector'; Package = './connector/cmd/facepal-connector';
           Port = 18443; ManagementPort = 19080; Health = '/readyz'; Database = '';
           Needs = @(); Tools = @('go', 'openssl'); Secrets = @(); DevSecrets = @();
           Env = @{}; Files = @{}; Notes = @('Red zone. The installer writes a Linux layout (systemd); install it on the bank''s Linux server as connector/README.md says.',
                                             'Here the binary is built and checked: .local\bin\facepal-connector.exe version') }
    )
}
