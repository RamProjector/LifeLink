import { withSupabase } from "npm:@supabase/server@1";

const BUCKET = "lifelink-chat-attachments";
const MAX_BYTES = 10 * 1024 * 1024;
const MIME_EXTENSIONS: Record<string, string> = {
  "image/jpeg": "jpg",
  "image/png": "png",
  "image/webp": "webp",
};
const corsHeaders = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

function json(status: number, payload: Record<string, unknown>) {
  return new Response(JSON.stringify(payload), {
    status,
    headers: { ...corsHeaders, "Content-Type": "application/json", "Cache-Control": "no-store" },
  });
}

async function ensurePrivateBucket(admin: any) {
  const { data, error } = await admin.storage.getBucket(BUCKET);
  if (error && !/not found|does not exist/i.test(String(error.message ?? error))) {
    throw new Error("Storage bucket lookup failed.");
  }
  if (!data) {
    const created = await admin.storage.createBucket(BUCKET, {
      public: false,
      fileSizeLimit: MAX_BYTES,
      allowedMimeTypes: Object.keys(MIME_EXTENSIONS),
    });
    if (created.error && !/already exists/i.test(String(created.error.message ?? created.error))) {
      throw new Error("Private attachment bucket could not be created.");
    }
  } else {
    if (data.public) throw new Error("The attachment bucket must remain private.");
    const expectedMimeTypes = Object.keys(MIME_EXTENSIONS).sort();
    const configuredMimeTypes = Array.isArray(data.allowedMimeTypes)
      ? [...data.allowedMimeTypes].sort()
      : [];
    const needsUpdate =
      Number(data.fileSizeLimit) !== MAX_BYTES ||
      configuredMimeTypes.length !== expectedMimeTypes.length ||
      expectedMimeTypes.some((mimeType, index) => configuredMimeTypes[index] !== mimeType);
    if (needsUpdate) {
      const updated = await admin.storage.updateBucket(BUCKET, {
        public: false,
        fileSizeLimit: MAX_BYTES,
        allowedMimeTypes: expectedMimeTypes,
      });
      if (updated.error) throw new Error("Private attachment bucket restrictions could not be enforced.");
    }
  }
}

export default {
  fetch: withSupabase({ auth: "user" }, async (request: Request, ctx: any) => {
    if (request.method === "OPTIONS") return new Response("ok", { headers: corsHeaders });
    if (request.method !== "POST") return json(405, { error: "method_not_allowed" });
    const userId = String(ctx.userClaims?.id ?? "");
    if (!userId) return json(401, { error: "unauthorized" });

    let input: any;
    try {
      input = await request.json();
    } catch {
      return json(400, { error: "invalid_json" });
    }

    const action = String(input.action ?? "");
    const conversationId = String(input.conversation_id ?? "");
    const storagePath = String(input.storage_path ?? "");
    const segments = storagePath.split("/");
    if (
      !conversationId ||
      conversationId.length > 128 ||
      !storagePath ||
      storagePath.length > 512 ||
      segments.length !== 3 ||
      segments.some((part: string) => !part || part === "." || part === ".." || part.includes("\\"))
    ) return json(400, { error: "invalid_attachment_reference" });

    const admin = ctx.supabaseAdmin;
    const storageBase = `${Deno.env.get("SUPABASE_URL")}/storage/v1/`;
    try {
      const { data: conversation, error: conversationError } = await admin
        .from("conversations")
        .select("id, requester_id, donor_id")
        .eq("id", conversationId)
        .maybeSingle();
      if (conversationError) throw new Error("Conversation authorization could not be checked.");
      if (!conversation) return json(403, { error: "not_a_conversation_participant" });

      let isParticipant = conversation.requester_id === userId;
      if (!isParticipant) {
        const { data: donor, error: donorError } = await admin
          .from("donors")
          .select("id, user_id")
          .eq("id", conversation.donor_id)
          .maybeSingle();
        if (donorError) throw new Error("Donor authorization could not be checked.");
        isParticipant = Boolean(donor && (donor.user_id ?? donor.id) === userId);
      }
      if (!isParticipant) return json(403, { error: "not_a_conversation_participant" });

      await ensurePrivateBucket(admin);

      if (action === "create-upload") {
        const mimeType = String(input.mime_type ?? "");
        const extension = MIME_EXTENSIONS[mimeType];
        const attachmentId = segments[2].split(".")[0];
        if (
          !extension ||
          !/^[0-9a-f-]{36}$/i.test(attachmentId) ||
          storagePath !== `${conversationId}/${userId}/${attachmentId}.${extension}`
        ) return json(400, { error: "invalid_upload_path_or_type" });

        // The path contains the conversation, authenticated uploader, and stable UUID.
        // Allow an exact-path retry so a process restart can safely replay the same staged bytes.
        const { data, error } = await admin.storage.from(BUCKET).createSignedUploadUrl(storagePath, {
          upsert: true,
        });
        if (error || !data?.signedUrl) throw new Error("A signed upload URL could not be created.");
        return json(200, {
          signed_url: new URL(data.signedUrl, storageBase).toString(),
          token: data.token,
        });
      }

      if (action === "signed-download") {
        const isUploaderPath = segments[0] === conversationId && segments[1] === userId;
        const { data: attachment, error: attachmentError } = await admin
          .from("conversation_attachments")
          .select("id, uploader_id")
          .eq("conversation_id", conversationId)
          .eq("storage_path", storagePath)
          .maybeSingle();
        if (attachmentError) throw new Error("Attachment authorization could not be checked.");

        let isSent = false;
        if (attachment?.id && segments[1] === attachment.uploader_id) {
          const { data: message, error: messageError } = await admin
            .from("messages")
            .select("id")
            .eq("conversation_id", conversationId)
            .eq("attachment_id", attachment.id)
            .maybeSingle();
          if (messageError) throw new Error("Attachment message authorization could not be checked.");
          isSent = Boolean(message?.id);
        }
        if (!isUploaderPath && !isSent) return json(403, { error: "attachment_not_available" });

        const { data, error } = await admin.storage.from(BUCKET).createSignedUrl(storagePath, 90);
        if (error || !data?.signedUrl) return json(404, { error: "attachment_not_found" });
        return json(200, { signed_url: new URL(data.signedUrl, storageBase).toString() });
      }

      if (action === "delete-unregistered") {
        if (segments[0] !== conversationId || segments[1] !== userId) {
          return json(403, { error: "not_attachment_uploader" });
        }
        const { data: attachment, error: attachmentError } = await admin
          .from("conversation_attachments")
          .select("id")
          .eq("conversation_id", conversationId)
          .eq("storage_path", storagePath)
          .maybeSingle();
        if (attachmentError) throw new Error("Attachment registration could not be checked.");
        if (attachment) return json(409, { error: "registered_attachment_cannot_be_deleted_here" });
        const { error } = await admin.storage.from(BUCKET).remove([storagePath]);
        if (error && !/not found/i.test(String(error.message ?? error))) {
          throw new Error("The unregistered attachment could not be removed.");
        }
        return json(200, { deleted: true });
      }

      return json(400, { error: "unsupported_action" });
    } catch (_error) {
      return json(503, { error: "private_attachment_storage_unavailable" });
    }
  }),
};
