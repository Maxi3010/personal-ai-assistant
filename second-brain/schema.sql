-- Installed inside the dedicated schema by migrate.py. No changes to Spring tables.
CREATE FUNCTION fold(input text) RETURNS text
    LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE
    AS $$ SELECT replace(translate(lower(input), 'äöüáàâéèêíìîóòôúùûçñ', 'aouaaaeeeiiiooouuucn'), 'ß', 'ss') $$;

CREATE TABLE notes (
    id text COLLATE "C" PRIMARY KEY CHECK(id ~ '^[0-9a-f]{32}$'),
    title text NOT NULL CHECK(length(title) BETWEEN 1 AND 160),
    body text NOT NULL CHECK(length(body) BETWEEN 1 AND 20000),
    tags jsonb NOT NULL CHECK(jsonb_typeof(tags)='array'),
    source text NOT NULL DEFAULT '',
    created timestamptz NOT NULL DEFAULT now(),
    updated timestamptz NOT NULL DEFAULT now(),
    version integer NOT NULL DEFAULT 1 CHECK(version > 0),
    search_doc tsvector GENERATED ALWAYS AS (
        setweight(to_tsvector('simple'::regconfig,fold(title)), 'A') ||
        setweight(to_tsvector('simple'::regconfig,fold(tags::text)), 'B') ||
        setweight(to_tsvector('simple'::regconfig,fold(body)), 'D')
    ) STORED
);
CREATE INDEX recent ON notes(updated DESC);
CREATE INDEX note_search ON notes USING gin(search_doc);

CREATE TABLE links (
    a text COLLATE "C" NOT NULL REFERENCES notes(id),
    b text COLLATE "C" NOT NULL REFERENCES notes(id),
    PRIMARY KEY (a,b), CHECK (a<b)
);
CREATE INDEX reverse_link ON links(b);

CREATE TABLE observations (
    id text PRIMARY KEY,
    company text NOT NULL,
    metric text NOT NULL,
    unit text NOT NULL,
    observed_on date NOT NULL,
    amount numeric NOT NULL,
    source text NOT NULL CHECK(length(trim(source)) > 0),
    note_id text COLLATE "C" REFERENCES notes(id),
    created timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX one_measurement ON observations(lower(company), lower(metric), unit, observed_on DESC);
CREATE INDEX compare_metric ON observations(lower(metric),unit,observed_on DESC);

CREATE TABLE imports (
    fingerprint text PRIMARY KEY,
    notes_count integer NOT NULL,
    links_count integer NOT NULL,
    imported_at timestamptz NOT NULL DEFAULT now()
);
