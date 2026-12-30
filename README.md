# REAL SMP — Diamond Economy

Standalone Paper economy plugin for REAL SMP.

## Target environment
- Paper 1.21.11
- Java 21 bytecode (runs on Java 25)
- MariaDB 11.8+
- Vault economy provider

## Integrations
Diamond Economy exposes a Vault economy service so AdvancedRegionMarket 3.5.5 and other Vault-compatible plugins can use the same Diamond balances.

## Principles
- Integer-only Diamond balances
- MariaDB persistence and permanent transaction history
- Atomic transfers and balance changes
- Physical Diamond deposit and withdrawal
- Offline-player payments

Production database credentials must be configured on the server and must not be committed to this repository.
