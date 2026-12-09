-- PostgreSQL baseline from the ClaimTrace Alembic schema at revision 0033.

CREATE TABLE public.check_messages (
    id character varying(32) NOT NULL,
    check_id character varying(32) NOT NULL,
    question text NOT NULL,
    answer text NOT NULL,
    model text,
    created_at timestamp with time zone NOT NULL,
    files json,
    reference json,
    sources json
);

CREATE TABLE public.checks (
    id character varying(32) NOT NULL,
    title text NOT NULL,
    input_type character varying(8) NOT NULL,
    input_text text,
    input_url text,
    files json,
    article json,
    status character varying(16) NOT NULL,
    error_message text,
    judge_ids json NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    completed_at timestamp with time zone,
    progress json,
    cleared_followups integer DEFAULT 0 NOT NULL,
    user_id character varying(32),
    review json,
    input_suggestions json,
    search_model text,
    search_instructions text,
    search_options json,
    api_provider json,
    runner character varying(8) DEFAULT 'python'::character varying NOT NULL,
    worker_started_at timestamp with time zone
);

CREATE TABLE public.claims (
    id character varying(32) NOT NULL,
    check_id character varying(32) NOT NULL,
    "position" integer NOT NULL,
    text text NOT NULL,
    topic text,
    time_context text,
    checkworthy_score double precision,
    status character varying(16) NOT NULL,
    unavailable_reason text,
    price_chart json,
    location_map json,
    heat_map json,
    country_map json,
    seat_chart json,
    election_map json,
    rephrased_from text,
    incident_map json,
    pie_chart json,
    match_result json,
    stock_heatmap_markets json,
    population_pyramid json,
    bar_chart json,
    route_map json,
    translations json
);

CREATE TABLE public.evidence (
    id character varying(32) NOT NULL,
    claim_id character varying(32) NOT NULL,
    source_id character varying(32) NOT NULL,
    "position" integer NOT NULL,
    excerpt text NOT NULL,
    relation character varying(16) NOT NULL,
    translations json
);

CREATE TABLE public.feedback (
    id character varying(32) NOT NULL,
    check_id character varying(32) NOT NULL,
    helpful boolean NOT NULL,
    comment text,
    created_at timestamp with time zone NOT NULL
);

CREATE TABLE public.sources (
    id character varying(32) NOT NULL,
    check_id character varying(32) NOT NULL,
    url text NOT NULL,
    title text NOT NULL,
    publisher text,
    published_at character varying(10),
    image_url text,
    text text NOT NULL,
    retrieved_at timestamp with time zone NOT NULL
);

CREATE TABLE public.user_sessions (
    id character varying(32) NOT NULL,
    user_id character varying(32) NOT NULL,
    token_hash character varying(64) NOT NULL,
    created_at timestamp with time zone NOT NULL,
    expires_at timestamp with time zone NOT NULL
);

CREATE TABLE public.users (
    id character varying(32) NOT NULL,
    username character varying(64) NOT NULL,
    password_hash text NOT NULL,
    created_at timestamp with time zone NOT NULL,
    avatar text,
    preferred_source_language character varying(2),
    preferred_search_model_id character varying(64),
    search_instructions text,
    search_options json,
    api_provider json
);

CREATE TABLE public.verdicts (
    id character varying(32) NOT NULL,
    claim_id character varying(32) NOT NULL,
    version integer NOT NULL,
    kind character varying(20) NOT NULL,
    label character varying(24) NOT NULL,
    explanation text NOT NULL,
    evidence_ids json NOT NULL,
    citation_freshness json,
    attachments json,
    model json,
    judges json,
    author text NOT NULL,
    created_at timestamp with time zone NOT NULL,
    translations json
);

ALTER TABLE ONLY public.check_messages
    ADD CONSTRAINT check_messages_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.checks
    ADD CONSTRAINT checks_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.claims
    ADD CONSTRAINT claims_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.evidence
    ADD CONSTRAINT evidence_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.feedback
    ADD CONSTRAINT feedback_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.sources
    ADD CONSTRAINT sources_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.user_sessions
    ADD CONSTRAINT user_sessions_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.user_sessions
    ADD CONSTRAINT user_sessions_token_hash_key UNIQUE (token_hash);

ALTER TABLE ONLY public.users
    ADD CONSTRAINT users_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.users
    ADD CONSTRAINT users_username_key UNIQUE (username);

ALTER TABLE ONLY public.verdicts
    ADD CONSTRAINT verdicts_pkey PRIMARY KEY (id);

CREATE INDEX ix_check_messages_check_id ON public.check_messages USING btree (check_id);

CREATE INDEX ix_checks_created_at ON public.checks USING btree (created_at);

CREATE INDEX ix_checks_status ON public.checks USING btree (status);

CREATE INDEX ix_checks_user_id ON public.checks USING btree (user_id);

CREATE INDEX ix_claims_check_id ON public.claims USING btree (check_id);

CREATE INDEX ix_evidence_claim_id ON public.evidence USING btree (claim_id);

CREATE INDEX ix_feedback_check_id ON public.feedback USING btree (check_id);

CREATE INDEX ix_sources_check_id ON public.sources USING btree (check_id);

CREATE INDEX ix_user_sessions_user_id ON public.user_sessions USING btree (user_id);

CREATE INDEX ix_verdicts_claim_id ON public.verdicts USING btree (claim_id);

ALTER TABLE ONLY public.check_messages
    ADD CONSTRAINT check_messages_check_id_fkey FOREIGN KEY (check_id) REFERENCES public.checks(id);

ALTER TABLE ONLY public.claims
    ADD CONSTRAINT claims_check_id_fkey FOREIGN KEY (check_id) REFERENCES public.checks(id);

ALTER TABLE ONLY public.evidence
    ADD CONSTRAINT evidence_claim_id_fkey FOREIGN KEY (claim_id) REFERENCES public.claims(id);

ALTER TABLE ONLY public.evidence
    ADD CONSTRAINT evidence_source_id_fkey FOREIGN KEY (source_id) REFERENCES public.sources(id);

ALTER TABLE ONLY public.feedback
    ADD CONSTRAINT feedback_check_id_fkey FOREIGN KEY (check_id) REFERENCES public.checks(id);

ALTER TABLE ONLY public.checks
    ADD CONSTRAINT fk_checks_user_id_users FOREIGN KEY (user_id) REFERENCES public.users(id);

ALTER TABLE ONLY public.sources
    ADD CONSTRAINT sources_check_id_fkey FOREIGN KEY (check_id) REFERENCES public.checks(id);

ALTER TABLE ONLY public.user_sessions
    ADD CONSTRAINT user_sessions_user_id_fkey FOREIGN KEY (user_id) REFERENCES public.users(id) ON DELETE CASCADE;

ALTER TABLE ONLY public.verdicts
    ADD CONSTRAINT verdicts_claim_id_fkey FOREIGN KEY (claim_id) REFERENCES public.claims(id);
