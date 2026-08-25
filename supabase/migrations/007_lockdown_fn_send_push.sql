-- fn_send_push is an INTERNAL helper only, called via `perform` from other
-- SECURITY DEFINER functions — it has no ownership check, so leaving it
-- callable by `authenticated` would let any signed-in user spam push
-- notifications to an arbitrary other profile_id. Caught via a self-review
-- of the security advisor output after deploying 006, fixed same session.
revoke execute on function public.fn_send_push(uuid, text, text) from authenticated;
