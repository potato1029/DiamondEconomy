# REAL SMP — Diamond Economy

Standalone Paper economy plugin for REAL SMP.

## Target environment
- Paper 1.21.11
- Java 21 bytecode (runs on Java 25)
- MariaDB 11.8+
- Vault economy provider

## Implemented in the current alpha
- Integer-only Diamond balances stored in MariaDB.
- Atomic player-to-player transfers, including offline recipients.
- Physical Diamond and Diamond Block deposits (configurable block value; default 9).
- Physical Diamond withdrawals, with inventory overflow dropped near the player.
- Admin give/take/set commands, transaction history, and balance leaderboard.
- Vault Economy provider intended for AdvancedRegionMarket 3.5.5 and other Vault integrations.
- Configurable MiniMessage messages and currency settings.

## Commands
- /bal [player]
- /pay <player> <amount>
- /deposit
- /withdraw <amount>
- /eco give|take|set <player> <amount>
- /eco history <player>
- /baltop [page]

## Installation notes
Install Vault and this plugin on the SMP backend only. Configure the MariaDB connection in plugins/DiamondEconomy/config.yml. Do not install another active Vault economy provider alongside DiamondEconomy. AdvancedRegionMarket should use Vault's registered economy service.

Database credentials are intentionally excluded from source control. Transaction history is retained in the database; no cleanup task is configured.
