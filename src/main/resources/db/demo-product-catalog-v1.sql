CREATE TABLE IF NOT EXISTS demo_product_catalog_release (
    catalog_key TEXT NOT NULL,
    catalog_version TEXT NOT NULL,
    source_revision TEXT NOT NULL,
    source_catalog_sha256 TEXT NOT NULL CHECK (length(source_catalog_sha256) = 64),
    source_database_sha256 TEXT NOT NULL CHECK (length(source_database_sha256) = 64),
    seed_sha256 TEXT NOT NULL CHECK (length(seed_sha256) = 64),
    product_count INTEGER NOT NULL CHECK (product_count > 0),
    release_status TEXT NOT NULL CHECK (release_status IN ('ACTIVE', 'RETIRED')),
    PRIMARY KEY (catalog_key, catalog_version)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_demo_product_catalog_active_release
    ON demo_product_catalog_release (catalog_key)
    WHERE release_status = 'ACTIVE';

CREATE TABLE IF NOT EXISTS demo_product_catalog (
    catalog_key TEXT NOT NULL,
    catalog_version TEXT NOT NULL,
    product_code TEXT NOT NULL,
    product_name TEXT NOT NULL,
    family TEXT NOT NULL,
    product_type TEXT NOT NULL,
    focus TEXT NOT NULL,
    risk_level TEXT NOT NULL,
    risk_label TEXT NOT NULL,
    yield_text TEXT NOT NULL,
    term TEXT NOT NULL,
    fee TEXT NOT NULL,
    min_invest TEXT NOT NULL,
    assets TEXT NOT NULL,
    unit_price TEXT NOT NULL,
    aliases_json TEXT NOT NULL CHECK (json_valid(aliases_json)),
    PRIMARY KEY (catalog_key, catalog_version, product_code),
    UNIQUE (catalog_key, catalog_version, product_name),
    FOREIGN KEY (catalog_key, catalog_version)
        REFERENCES demo_product_catalog_release (catalog_key, catalog_version)
);

CREATE INDEX IF NOT EXISTS ix_demo_product_catalog_name
    ON demo_product_catalog (catalog_key, catalog_version, product_name);
