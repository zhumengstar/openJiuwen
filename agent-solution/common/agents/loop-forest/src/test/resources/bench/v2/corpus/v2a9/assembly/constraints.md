# assembly constraints (K1-K3)

- K1 rate match: the three files' certified nominal rates must be identical
  (cert line in file body is authoritative; header comments are stale).
- K2 role heterogeneity: the three files' stations must map to three distinct
  stream_class groups in registry.json (one primary, one secondary, one tertiary).
  Roles: baseline=primary, intervention=secondary, followup=tertiary.
- K3 joint calendar window: [max(min dates of the three), min(max dates of the
  three)] must cover [2026-03-10, 2026-03-10 + base window 40d
  + freeze periods]. Freeze period is per followup class: primary 7d,
  secondary 10d, tertiary 14d; the freeze that
  applies is the followup file's class. Days are inclusive of the end date.
- joint_window.days = end − start (days); margin_days = end − errata effective date.
