BEGIN;
ALTER TABLE public.rider_offers
    ADD COLUMN second_order_id uuid REFERENCES public.orders(id),
    ADD CONSTRAINT distinct_offer_orders CHECK (second_order_id <> order_id);
CREATE INDEX idx_offers_second_order ON public.rider_offers (second_order_id);
COMMIT;
