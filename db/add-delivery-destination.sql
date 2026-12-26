-- Run once on databases initialized before delivery coordinates were introduced.
ALTER TABLE public.orders
    ADD COLUMN delivery_latitude double precision,
    ADD COLUMN delivery_longitude double precision,
    ADD CONSTRAINT orders_destination_check CHECK (
        (delivery_latitude IS NULL AND delivery_longitude IS NULL) OR
        (delivery_latitude IS NOT NULL AND delivery_longitude IS NOT NULL AND
         delivery_latitude BETWEEN -90 AND 90 AND delivery_longitude BETWEEN -180 AND 180));
