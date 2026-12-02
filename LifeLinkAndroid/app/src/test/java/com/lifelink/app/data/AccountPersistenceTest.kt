package com.lifelink.app.data

import android.content.Context
import android.util.Base64
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import com.google.gson.Gson
import com.lifelink.app.R
import com.lifelink.app.core.auth.AuthSession
import com.lifelink.app.core.auth.AuthSessionStore
import com.lifelink.app.core.auth.TestSessionCipher
import com.lifelink.app.data.local.ActiveRequestEntity
import com.lifelink.app.data.local.DonorRequestEntity
import com.lifelink.app.data.local.EmergencyRequestDraftEntity
import com.lifelink.app.data.local.LifeLinkDatabase
import com.lifelink.app.data.local.PendingSubmissionEntity
import com.lifelink.app.data.local.PendingSubmissionProcessor
import com.lifelink.app.data.remote.EmergencyRequestUpdateRequest
import com.lifelink.app.data.repository.UpdatesRepository
import com.lifelink.app.domain.EmergencyRequestDraft
import com.lifelink.app.domain.RequestLocationSource
import com.lifelink.app.domain.SubmitResult
import com.lifelink.app.domain.UpdateType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

private fun readExcludedSharedPreferences(context: Context): Map<String, Set<String>> {
    val parser = context.resources.getXml(R.xml.data_extraction_rules)
    val excluded = mutableMapOf<String, MutableSet<String>>()
    var section = ""

    while (parser.next() != XmlPullParser.END_DOCUMENT) {
        if (parser.eventType != XmlPullParser.START_TAG) continue
        when (parser.name) {
            "cloud-backup", "device-transfer" -> section = parser.name
            "exclude" -> addSharedPreferenceExclusion(parser, section, excluded)
        }
    }
    parser.close()
    return excluded
}

private fun addSharedPreferenceExclusion(
    parser: XmlPullParser,
    section: String,
    excluded: MutableMap<String, MutableSet<String>>,
) {
    if (parser.getAttributeValue(null, "domain") != "sharedpref") return
    val path = parser.getAttributeValue(null, "path") ?: return
    excluded.getOrPut(section) { mutableSetOf() }.add(path)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class AccountPersistenceTest {
    private lateinit var db: LifeLinkDatabase

    @Test fun authPreferencesAreExcludedFromCloudBackupAndDeviceTransfer() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val excluded = readExcludedSharedPreferences(context)
        val authPreferences = setOf("lifelink_auth.xml", "lifelink_auth_secure.xml")

        assertTrue(authPreferences.all { it in excluded["cloud-backup"].orEmpty() })
        assertTrue(authPreferences.all { it in excluded["device-transfer"].orEmpty() })
    }

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("lifelink_auth_secure", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("lifelink_auth", Context.MODE_PRIVATE).edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), LifeLinkDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After fun tearDown() {
        db.close()
    }

    @Test fun sameEventIdHasIndependentReadStatePerAccountAndPrivatePreview() = runBlocking {
        val alice = UpdatesRepository(db.updateDao(), "alice")
        val bob = UpdatesRepository(db.updateDao(), "bob")
        alice.record("event", UpdateType.ACCOUNT)
        bob.record("event", UpdateType.ACCOUNT)
        alice.markAllRead()
        alice.record("event", UpdateType.ACCOUNT)

        val aliceUpdate = alice.observe().first().single()
        val bobUpdate = bob.observe().first().single()
        assertTrue(aliceUpdate.isRead)
        assertFalse(bobUpdate.isRead)
        assertEquals("Account update", bobUpdate.title)
        assertEquals("Open LifeLink to view this update.", bobUpdate.body)
        assertEquals(1, alice.observe().first().size)
        db.clearLocalAccountData("alice")
        assertTrue(alice.observe().first().isEmpty())
        assertEquals(bobUpdate, bob.observe().first().single())
    }

    @Test fun draftsAndRetryPayloadsAreReadAndDeletedOnlyByTheirOwner() = runBlocking {
        for (owner in listOf("alice", "bob", "")) {
            db.emergencyRequestDraftDao().upsert(draft(owner))
            db.pendingSubmissionDao().upsert(PendingSubmissionEntity(owner, "draft", "payload-$owner"))
        }
        assertEquals("alice", db.emergencyRequestDraftDao().findById("alice", "draft")?.ownerId)
        assertEquals("manual_pin", db.emergencyRequestDraftDao().findById("alice", "draft")?.locationSource)
        assertNull(db.emergencyRequestDraftDao().findById("new-account", "draft"))
        assertNull(db.pendingSubmissionDao().findById("alice", "other-draft"))
        assertEquals("payload-bob", db.pendingSubmissionDao().findById("bob", "draft")?.payloadJson)
        db.emergencyRequestDraftDao().deleteById("alice", "draft")
        db.pendingSubmissionDao().delete("alice", "draft")
        assertNotNull(db.emergencyRequestDraftDao().findById("bob", "draft"))
        assertNotNull(db.pendingSubmissionDao().findById("bob", "draft"))
    }

    @Test fun latestDraftLookupIsScopedAndUsesMostRecentSave() = runBlocking {
        db.emergencyRequestDraftDao().upsert(draft("alice").copy(id = "alice-old", updatedAtEpochMillis = 1))
        db.emergencyRequestDraftDao().upsert(draft("alice").copy(id = "alice-new", updatedAtEpochMillis = 2))
        db.emergencyRequestDraftDao().upsert(draft("bob").copy(id = "bob-latest", updatedAtEpochMillis = 99))

        assertEquals("alice-new", db.emergencyRequestDraftDao().findLatestUnqueued("alice")?.id)
        assertEquals("bob-latest", db.emergencyRequestDraftDao().findLatestUnqueued("bob")?.id)
        assertNull(db.emergencyRequestDraftDao().findLatestUnqueued("new-account"))

        db.pendingSubmissionDao().upsert(PendingSubmissionEntity("alice", "alice-new", "queued-payload"))
        assertEquals("alice-old", db.emergencyRequestDraftDao().findLatestUnqueued("alice")?.id)
        db.pendingSubmissionDao().upsert(PendingSubmissionEntity("alice", "alice-old", "queued-payload"))
        assertNull(db.emergencyRequestDraftDao().findLatestUnqueued("alice"))
    }

    @Test fun staleEditCannotReplaceANewerActiveRequest() = runBlocking {
        val dao = db.activeRequestDao()
        dao.upsert(
            ActiveRequestEntity(
                requestId = "newer-request",
                ownerId = "alice",
                status = "MATCHING",
                notificationsCreated = 0,
                matchesResponded = 0,
                reason = null,
                lastUpdatedEpochMillis = 2,
            ),
        )
        val staleEdit = ActiveRequestEntity(
            requestId = "older-request",
            ownerId = "alice",
            status = "AWAITING_RESPONSES",
            notificationsCreated = 1,
            matchesResponded = 0,
            reason = null,
            lastUpdatedEpochMillis = 3,
        )

        assertFalse(dao.upsertIfLatestRequestMatches(staleEdit, "older-request"))
        assertEquals("newer-request", dao.findLatest("alice")?.requestId)
    }

    @Test fun donorReplacementIsScopedAndPrioritizesCriticalRequests() = runBlocking {
        val dao = db.donorDao()
        dao.upsertRequest(request("bob", "private"))
        dao.upsertRequest(request("alice", "stale"))
        dao.replaceRequests("alice", listOf(request("alice", "urgent"), request("alice", "critical", "critical")))
        assertEquals(listOf("critical", "urgent"), dao.observeRequests("alice").first().map { it.requestId })
        dao.replaceRequests("alice", emptyList())
        assertTrue(dao.observeRequests("alice").first().isEmpty())
        assertEquals("private", dao.observeRequests("bob").first().single().requestId)
    }

    @Test fun legacyCredentialsWithoutAnAccountIdRequireSignIn() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.getSharedPreferences("lifelink_auth", Context.MODE_PRIVATE)
        preferences.edit().clear().putString("access_token", "legacy-token").commit()
        assertNull(AuthSessionStore(context, TestSessionCipher()).session.value)
        preferences.edit().clear().commit()
    }

    @Test fun legacyPlaintextSessionMigratesToEncryptedPreferences() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val legacy = context.getSharedPreferences("lifelink_auth", Context.MODE_PRIVATE)
        val secure = context.getSharedPreferences("lifelink_auth_secure", Context.MODE_PRIVATE)
        legacy.edit().clear()
            .putString("access_token", "legacy-access-token")
            .putString("refresh_token", "legacy-refresh-token")
            .putString("user_id", "legacy-user")
            .putString("email", "legacy@example.test")
            .commit()
        secure.edit().clear().commit()

        val store = AuthSessionStore(context, TestSessionCipher())

        assertEquals("legacy-access-token", store.session.value?.accessToken)
        assertEquals("legacy-refresh-token", store.session.value?.refreshToken)
        assertEquals("legacy-user", store.session.value?.userId)
        assertTrue(legacy.all.isEmpty())
        val ciphertext = secure.getString("session_ciphertext", null)
        assertNotNull(ciphertext)
        assertFalse(ciphertext!!.contains("legacy-access-token"))
        assertFalse(secure.contains("access_token"))
        store.clear()
    }

    @Test fun encryptedSessionRecoveryRemovesStrandedLegacyPlaintext() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val legacy = context.getSharedPreferences("lifelink_auth", Context.MODE_PRIVATE)
        val secure = context.getSharedPreferences("lifelink_auth_secure", Context.MODE_PRIVATE)
        legacy.edit().clear().commit()
        secure.edit().clear().commit()
        val saved = AuthSession("secure-access", "secure-refresh", "secure-user", "secure@example.test")
        AuthSessionStore(context, TestSessionCipher()).save(saved)

        // Simulate a process interruption after the encrypted write but before
        // the legacy plaintext preference file was cleared.
        legacy.edit()
            .putString("access_token", "stranded-plaintext-token")
            .putString("refresh_token", "stranded-plaintext-refresh")
            .putString("user_id", "secure-user")
            .commit()

        val restored = AuthSessionStore(context, TestSessionCipher())

        assertEquals(saved, restored.session.value)
        assertTrue(legacy.all.isEmpty())
        restored.clear()
    }

    @Test fun tamperedEncryptedSessionFailsAuthenticationAndRequiresSignIn() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val secure = context.getSharedPreferences("lifelink_auth_secure", Context.MODE_PRIVATE)
        secure.edit().clear().commit()
        AuthSessionStore(context, TestSessionCipher()).save(
            AuthSession(
                accessToken = "protected-access",
                refreshToken = "protected-refresh",
                userId = "protected-user",
                email = "protected@example.test",
            ),
        )

        secure.edit()
            .putString("session_ciphertext", Base64.encodeToString(ByteArray(80) { 1 }, Base64.NO_WRAP))
            .commit()

        val restored = AuthSessionStore(context, TestSessionCipher())

        assertNull(restored.session.value)
        assertTrue(secure.all.isEmpty())
        restored.clear()
    }

    @Test fun unreadableEncryptedSessionIsDiscardedAndRequiresSignIn() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val secure = context.getSharedPreferences("lifelink_auth_secure", Context.MODE_PRIVATE)
        secure.edit().clear()
            .putString("session_iv", "invalid-iv")
            .putString("session_ciphertext", "invalid-ciphertext")
            .commit()

        val store = AuthSessionStore(context, TestSessionCipher())

        assertNull(store.session.value)
        assertTrue(secure.all.isEmpty())
        store.clear()
    }

    @Test fun accountRemovalTriggersCleanupWithoutAnActivity() = runBlocking {
        val removedAccounts = mutableListOf<String>()
        val store = AuthSessionStore(ApplicationProvider.getApplicationContext<Context>(), TestSessionCipher()) {
            removedAccounts += it
            null
        }
        val alice = AuthSession("alice-token", "refresh", "alice", "alice@example.test")
        store.save(alice)
        assertTrue(store.replace(alice, alice.copy(accessToken = "refreshed-token")))
        assertTrue(removedAccounts.isEmpty())

        val bob = alice.copy(userId = "bob", accessToken = "bob-token")
        store.save(bob)
        assertEquals(listOf("alice"), removedAccounts)
        assertFalse(store.replace(alice, null))
        assertEquals(listOf("alice"), removedAccounts)

        // Token expiration and explicit sign-out share the same cleanup hook.
        assertTrue(store.replace(bob, null))
        assertEquals(listOf("alice", "bob"), removedAccounts)
        store.clear()
        assertEquals(listOf("alice", "bob"), removedAccounts)
        store.save(alice)
        store.clear()
        assertEquals(listOf("alice", "bob", "alice"), removedAccounts)
    }

    @Test fun sameAccountSignInWaitsForCleanupBeforeWritingNewData() = runBlocking {
        val releaseCleanup = CompletableDeferred<Unit>()
        val store = AuthSessionStore(ApplicationProvider.getApplicationContext<Context>(), TestSessionCipher()) { owner ->
            launch {
                releaseCleanup.await()
                db.clearLocalAccountData(owner)
            }
        }
        val alice = AuthSession("alice-token", "refresh", "alice", "alice@example.test")
        store.save(alice)
        db.pendingSubmissionDao().upsert(PendingSubmissionEntity("alice", "old", "old-payload"))
        store.clear()
        val signIn = async(start = CoroutineStart.UNDISPATCHED) {
            store.save(alice.copy(accessToken = "new-token"))
            db.pendingSubmissionDao().upsert(PendingSubmissionEntity("alice", "new", "new-payload"))
        }
        assertFalse(signIn.isCompleted)
        assertNull(store.session.value)
        releaseCleanup.complete(Unit)
        signIn.await()
        assertEquals("new-token", store.session.value?.accessToken)
        assertNull(db.pendingSubmissionDao().findById("alice", "old"))
        assertNotNull(db.pendingSubmissionDao().findById("alice", "new"))
        store.clear()
    }

    @Test fun staleRefreshCannotRestoreSignedOutOrReplaceDifferentAccount() = runBlocking {
        val store = AuthSessionStore(ApplicationProvider.getApplicationContext<Context>(), TestSessionCipher())
        val alice = AuthSession("alice-token", "refresh", "alice", "alice@example.test")
        val bob = alice.copy(accessToken = "bob-token", userId = "bob")
        store.save(alice)
        store.clear()
        assertFalse(store.replace(alice, alice.copy(accessToken = "late-token")))
        assertNull(store.session.value)
        store.save(bob)
        assertFalse(store.replace(alice, null))
        assertEquals(bob, store.session.value)
        store.clear()
    }

    @Test fun retryUsesExactScheduledDraftAndNeverAnotherAccountsPayload() = runBlocking {
        val dao = db.pendingSubmissionDao()
        for ((owner, id) in listOf("alice" to "oldest", "bob" to "target", "alice" to "target")) {
            dao.upsert(PendingSubmissionEntity(owner, id, Gson().toJson(EmergencyRequestDraft(id = id))))
        }
        db.emergencyRequestDraftDao().upsert(draft("alice").copy(id = "target"))
        var submissions = 0
        val processor = PendingSubmissionProcessor(dao, { "alice" }, draftDao = db.emergencyRequestDraftDao()) { owner, draft ->
            submissions++
            assertEquals("alice", owner)
            assertEquals("target", draft.id)
            SubmitResult.ManualFallback("request", "Needs manual broadcast")
        }
        assertEquals(ListenableWorker.Result.success(), processor.process("bob", "target"))
        assertEquals(0, submissions)
        assertEquals(ListenableWorker.Result.success(), processor.process("alice", "target"))
        assertEquals(1, submissions)
        assertNull(dao.findById("alice", "target"))
        assertNull(db.emergencyRequestDraftDao().findById("alice", "target"))
        assertNotNull(dao.findById("alice", "oldest"))
        assertNotNull(dao.findById("bob", "target"))
    }

    @Test fun queuedLegacyLocationSourceIsNormalizedBeforeApiRequestMapping() = runBlocking {
        val legacyDraft = EmergencyRequestDraft(
            id = "legacy-draft",
            requesterLatitude = 11.24,
            requesterLongitude = 125.00,
            locationSource = RequestLocationSource.MANUAL_PIN,
        )
        val legacyPayload = Gson().toJson(legacyDraft)
            .replace("\"locationSource\":\"MANUAL_PIN\"", "\"locationSource\":\"manual_pin\"")
        db.pendingSubmissionDao().upsert(
            PendingSubmissionEntity("alice", legacyDraft.id, legacyPayload),
        )
        var submitted = false
        val processor = PendingSubmissionProcessor(db.pendingSubmissionDao(), { "alice" }) { _, draft ->
            submitted = true
            assertEquals(RequestLocationSource.MANUAL_PIN, draft.locationSource)
            assertEquals("manual_pin", EmergencyRequestUpdateRequest.from(draft).location.source)
            SubmitResult.ManualFallback("request", "Needs manual broadcast")
        }

        assertEquals(ListenableWorker.Result.success(), processor.process("alice", legacyDraft.id))
        assertTrue(submitted)
        assertNull(db.pendingSubmissionDao().findById("alice", legacyDraft.id))
    }

    @Test fun transientRetryFailureRetainsPayloadAndRecordsAttempt() = runBlocking {
        val dao = db.pendingSubmissionDao()
        dao.upsert(PendingSubmissionEntity("alice", "draft", Gson().toJson(EmergencyRequestDraft(id = "draft"))))
        val processor = PendingSubmissionProcessor(dao, { "alice" }) { _, _ -> SubmitResult.Error("Unavailable", retryable = true) }
        assertEquals(ListenableWorker.Result.retry(), processor.process("alice", "draft"))
        assertEquals(1, dao.findById("alice", "draft")?.attempts)
        assertEquals("Unavailable", dao.findById("alice", "draft")?.lastError)
        assertEquals(ListenableWorker.Result.failure(), processor.process(null, "draft"))
    }

    private fun request(owner: String, id: String, urgency: String = "urgent") =
        DonorRequestEntity(owner, id, "O-", 1, urgency, "Facility", "Area", 2.0, null)

    private fun draft(owner: String) = EmergencyRequestDraftEntity(
        ownerId = owner, id = "draft", bloodType = "O_NEG", units = 1, typeUnknown = false,
        urgency = "URGENT", responseDeadline = "Today", note = "Private note",
        facilityId = null, facilityName = null, facilityArea = null, facilityVerified = false,
        requesterLatitude = null, requesterLongitude = null, locationPrecisionMeters = 100,
        locationSource = "manual_pin", contactMethod = "IN_APP", genuineRequestConfirmed = true, sharingConsentConfirmed = true,
        aiMatchingEnabled = true, updatedAtEpochMillis = 1,
    )
}
