-- One database per service (each service owns its schema through Flyway). Safe to re-run.
SELECT 'CREATE DATABASE payment_request' WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'payment_request')\gexec
SELECT 'CREATE DATABASE fpid_vault' WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'fpid_vault')\gexec
SELECT 'CREATE DATABASE transaction_engine' WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'transaction_engine')\gexec
SELECT 'CREATE DATABASE merchant_api' WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'merchant_api')\gexec
SELECT 'CREATE DATABASE risk_engine' WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'risk_engine')\gexec
SELECT 'CREATE DATABASE token_service' WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'token_service')\gexec
SELECT 'CREATE DATABASE dashboard_bff' WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'dashboard_bff')\gexec
SELECT 'CREATE DATABASE gateway_api' WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'gateway_api')\gexec
SELECT 'CREATE DATABASE reconciliation' WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'reconciliation')\gexec
