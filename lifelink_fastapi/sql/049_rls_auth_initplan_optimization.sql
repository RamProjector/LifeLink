-- Hoist stable auth.uid() calls out of per-row RLS evaluation.
-- Ownership predicates and policy commands remain unchanged.
BEGIN;
ALTER POLICY "Users can create their own LifeLink profile" ON public.lifelink_profiles WITH CHECK (user_id::text = (SELECT auth.uid())::text);
ALTER POLICY "Users can read their own LifeLink profile" ON public.lifelink_profiles USING (user_id::text = (SELECT auth.uid())::text);
ALTER POLICY "Users can update their own LifeLink profile" ON public.lifelink_profiles USING (user_id::text = (SELECT auth.uid())::text) WITH CHECK (user_id::text = (SELECT auth.uid())::text);
ALTER POLICY "Requesters can create their own emergency requests" ON public.emergency_requests WITH CHECK (requester_id::text = (SELECT auth.uid())::text);
ALTER POLICY "Requesters can delete their own emergency requests" ON public.emergency_requests USING (requester_id::text = (SELECT auth.uid())::text);
ALTER POLICY "Requesters can read their own emergency requests" ON public.emergency_requests USING (requester_id::text = (SELECT auth.uid())::text);
ALTER POLICY "Requesters can update their own emergency requests" ON public.emergency_requests USING (requester_id::text = (SELECT auth.uid())::text) WITH CHECK (requester_id::text = (SELECT auth.uid())::text);
ALTER POLICY "Donors can create their own donor profile" ON public.donors WITH CHECK (user_id::text = (SELECT auth.uid())::text);
ALTER POLICY "Donors can delete their own donor profile" ON public.donors USING (user_id::text = (SELECT auth.uid())::text);
ALTER POLICY "Donors can read their own donor profile" ON public.donors USING (user_id::text = (SELECT auth.uid())::text);
ALTER POLICY "Donors can update their own donor profile" ON public.donors USING (user_id::text = (SELECT auth.uid())::text) WITH CHECK (user_id::text = (SELECT auth.uid())::text);
ALTER POLICY "Users can read their own contact requests" ON public.donor_contact_requests USING (
    requester_id::text = (SELECT auth.uid())::text
    OR EXISTS (
        SELECT 1 FROM public.donors d
        WHERE d.id::text = donor_contact_requests.donor_id::text
          AND d.user_id::text = (SELECT auth.uid())::text
    )
);
COMMIT;
