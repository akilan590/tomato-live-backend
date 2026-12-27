BEGIN;

CREATE TABLE public.dispatch_jobs (
    id uuid NOT NULL,
    attempts integer NOT NULL,
    created_at timestamptz NOT NULL,
    next_attempt_at timestamptz NOT NULL,
    status varchar(255) NOT NULL,
    updated_at timestamptz NOT NULL,
    order_id uuid NOT NULL,
    CONSTRAINT dispatch_jobs_status_check CHECK ((status IN ('PENDING', 'PROCESSING', 'COMPLETED', 'FAILED')))
);

CREATE TABLE public.order_items (
    id uuid NOT NULL,
    item_name varchar(150) NOT NULL,
    line_number integer NOT NULL,
    price numeric(12,2) NOT NULL,
    quantity integer NOT NULL,
    subtotal numeric(12,2) NOT NULL,
    order_id uuid NOT NULL,
    CONSTRAINT order_items_check CHECK (((line_number > 0) AND (TRIM(BOTH FROM item_name) <> '') AND (quantity > 0) AND (price > (0)::numeric) AND (subtotal = (price * (quantity)::numeric))))
);

CREATE TABLE public.orders (
    delivery_latitude double precision,
    delivery_longitude double precision,
    CONSTRAINT orders_destination_check CHECK (
        (delivery_latitude IS NULL AND delivery_longitude IS NULL) OR
        (delivery_latitude IS NOT NULL AND delivery_longitude IS NOT NULL AND
         delivery_latitude BETWEEN -90 AND 90 AND delivery_longitude BETWEEN -180 AND 180)),
    id uuid NOT NULL,
    created_at timestamptz NOT NULL,
    idempotency_key varchar(128) DEFAULT (gen_random_uuid()) NOT NULL,
    status varchar(20) NOT NULL,
    total numeric(12,2) NOT NULL,
    updated_at timestamptz NOT NULL,
    version bigint DEFAULT 0 NOT NULL,
    customer_id uuid NOT NULL,
    restaurant_id uuid NOT NULL,
    rider_id uuid,
    CONSTRAINT orders_status_check CHECK ((status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED'))),
    CONSTRAINT orders_total_check CHECK ((total >= (0)::numeric))
);

CREATE TABLE public.payments (
    event_id varchar(255) NOT NULL,
    amount numeric(12,2) NOT NULL,
    created_at timestamptz NOT NULL,
    order_id uuid NOT NULL,
    CONSTRAINT payments_check CHECK (((amount > (0)::numeric) AND (TRIM(BOTH FROM event_id) <> '')))
);

CREATE TABLE public.restaurants (
    id uuid NOT NULL,
    created_at timestamptz NOT NULL,
    latitude double precision NOT NULL,
    longitude double precision NOT NULL,
    name varchar(150) NOT NULL,
    CONSTRAINT restaurants_check CHECK (((TRIM(BOTH FROM name) <> '') AND ((latitude >= -90) AND (latitude <= 90)) AND ((longitude >= -180) AND (longitude <= 180))))
);

CREATE TABLE public.rider_locations (
    rider_id uuid NOT NULL,
    latitude double precision NOT NULL,
    longitude double precision NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT rider_locations_check CHECK ((((latitude >= -90) AND (latitude <= 90)) AND ((longitude >= -180) AND (longitude <= 180))))
);

CREATE TABLE public.rider_offers (
    second_order_id uuid,
    CONSTRAINT distinct_offer_orders CHECK (second_order_id <> order_id),
    id uuid NOT NULL,
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    status varchar(255) NOT NULL,
    order_id uuid NOT NULL,
    rider_id uuid NOT NULL,
    CONSTRAINT rider_offers_status_check CHECK ((status IN ('PENDING', 'ACCEPTED', 'REJECTED', 'EXPIRED')))
);

CREATE TABLE public.riders (
    id uuid NOT NULL,
    active boolean DEFAULT true NOT NULL,
    availability varchar(20) NOT NULL,
    available boolean DEFAULT false NOT NULL,
    capacity integer DEFAULT 2 NOT NULL,
    created_at timestamptz DEFAULT CURRENT_TIMESTAMP NOT NULL,
    last_location_update timestamptz,
    latitude double precision,
    longitude double precision,
    updated_at timestamptz DEFAULT CURRENT_TIMESTAMP NOT NULL,
    vehicle_type varchar(40) DEFAULT 'UNSPECIFIED' NOT NULL,
    CONSTRAINT riders_availability_check CHECK ((availability IN ('OFFLINE', 'AVAILABLE', 'BUSY'))),
    CONSTRAINT riders_check CHECK (((capacity > 0) AND (active OR (NOT available)) AND (((latitude IS NULL) AND (longitude IS NULL) AND (last_location_update IS NULL) AND ((availability) = 'OFFLINE')) OR ((latitude IS NOT NULL) AND (longitude IS NOT NULL) AND (last_location_update IS NOT NULL) AND ((latitude >= -90) AND (latitude <= 90)) AND ((longitude >= -180) AND (longitude <= 180))))))
);

CREATE TABLE public.users (
    id uuid NOT NULL,
    created_at timestamptz NOT NULL,
    email varchar(254) NOT NULL,
    name varchar(120) NOT NULL,
    password_hash varchar(255) NOT NULL,
    role varchar(20) NOT NULL,
    CONSTRAINT users_check CHECK (((TRIM(BOTH FROM name) <> '') AND (TRIM(BOTH FROM email) <> '') AND (TRIM(BOTH FROM password_hash) <> ''))),
    CONSTRAINT users_role_check CHECK ((role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')))
);

ALTER TABLE ONLY public.dispatch_jobs
    ADD CONSTRAINT dispatch_jobs_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.order_items
    ADD CONSTRAINT order_items_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.orders
    ADD CONSTRAINT orders_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.payments
    ADD CONSTRAINT payments_pkey PRIMARY KEY (event_id);

ALTER TABLE ONLY public.restaurants
    ADD CONSTRAINT restaurants_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.rider_locations
    ADD CONSTRAINT rider_locations_pkey PRIMARY KEY (rider_id);

ALTER TABLE ONLY public.rider_offers
    ADD CONSTRAINT rider_offers_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.riders
    ADD CONSTRAINT riders_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.users
    ADD CONSTRAINT uk6dotkott2kjsp8vw4d0m25fb7 UNIQUE (email);

ALTER TABLE ONLY public.payments
    ADD CONSTRAINT uk8vo36cen604as7etdfwmyjsxt UNIQUE (order_id);

ALTER TABLE ONLY public.order_items
    ADD CONSTRAINT uk_order_item_line UNIQUE (order_id, line_number);

ALTER TABLE ONLY public.orders
    ADD CONSTRAINT uk_orders_customer_key UNIQUE (customer_id, idempotency_key);

ALTER TABLE ONLY public.dispatch_jobs
    ADD CONSTRAINT uknim678ilhh74s7yh1f32c213m UNIQUE (order_id);

ALTER TABLE ONLY public.users
    ADD CONSTRAINT users_pkey PRIMARY KEY (id);

CREATE INDEX idx_dispatch_due ON public.dispatch_jobs USING btree (status, next_attempt_at);

CREATE INDEX idx_offers_expiry ON public.rider_offers USING btree (status, expires_at);

CREATE INDEX idx_offers_order ON public.rider_offers USING btree (order_id);
CREATE INDEX idx_offers_second_order ON public.rider_offers (second_order_id);
ALTER TABLE public.rider_offers ADD FOREIGN KEY (second_order_id) REFERENCES public.orders(id);

CREATE INDEX idx_offers_rider_status ON public.rider_offers USING btree (rider_id, status);

CREATE INDEX idx_orders_customer_created ON public.orders USING btree (customer_id, created_at);

CREATE INDEX idx_orders_restaurant_status ON public.orders USING btree (restaurant_id, status);

CREATE INDEX idx_orders_rider_status ON public.orders USING btree (rider_id, status);

CREATE INDEX idx_riders_availability_update ON public.riders USING btree (availability, last_location_update);

ALTER TABLE ONLY public.orders
    ADD CONSTRAINT fk2m9qulf12xm537bku3jnrrbup FOREIGN KEY (restaurant_id) REFERENCES public.restaurants(id);

ALTER TABLE ONLY public.payments
    ADD CONSTRAINT fk81gagumt0r8y3rmudcgpbk42l FOREIGN KEY (order_id) REFERENCES public.orders(id);

ALTER TABLE ONLY public.restaurants
    ADD CONSTRAINT fkas5ug3m99arj643hivtrc4cak FOREIGN KEY (id) REFERENCES public.users(id);

ALTER TABLE ONLY public.order_items
    ADD CONSTRAINT fkbioxgbv59vetrxe0ejfubep1w FOREIGN KEY (order_id) REFERENCES public.orders(id);

ALTER TABLE ONLY public.dispatch_jobs
    ADD CONSTRAINT fkfnuqo92jjimbjgmonfer6p0p7 FOREIGN KEY (order_id) REFERENCES public.orders(id);

ALTER TABLE ONLY public.orders
    ADD CONSTRAINT fkgls5mqn5hkvg5t0o76m9vsfqs FOREIGN KEY (rider_id) REFERENCES public.riders(id);

ALTER TABLE ONLY public.rider_locations
    ADD CONSTRAINT fkh9eiimc3r0p83xq65uvuy3dnj FOREIGN KEY (rider_id) REFERENCES public.riders(id);

ALTER TABLE ONLY public.rider_offers
    ADD CONSTRAINT fkkga8frrgxvi9trl3qjk012lts FOREIGN KEY (rider_id) REFERENCES public.riders(id);

ALTER TABLE ONLY public.riders
    ADD CONSTRAINT fkraj93tsv0nyh00jonl6emlpk6 FOREIGN KEY (id) REFERENCES public.users(id);

ALTER TABLE ONLY public.orders
    ADD CONSTRAINT fksjfs85qf6vmcurlx43cnc16gy FOREIGN KEY (customer_id) REFERENCES public.users(id);

ALTER TABLE ONLY public.rider_offers
    ADD CONSTRAINT fksw5s0e2p1olq2ygpljq6amf4t FOREIGN KEY (order_id) REFERENCES public.orders(id);

COMMIT;
