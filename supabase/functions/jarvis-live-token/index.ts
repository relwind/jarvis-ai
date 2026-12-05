import "jsr:@supabase/functions-js/edge-runtime.d.ts";

const MODEL = "models/gemini-3.8-live";
const GEMINI_TOKEN_ENDPOINT = "https://generativelanguage.googleapis.com/v1alpha/auth_tokens";

const corsHeaders = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
  "Content-Type": "application/json",
  "Cache-Control": "no-store",
};

Deno.serve(async (request: Request) => {
  if (request.method === "OPTIONS") {
    return new Response("ok", { headers: corsHeaders });
  }
  if (request.method !== "POST") {
    return Response.json({ error: "Méthode non autorisée." }, {
      status: 405,
      headers: corsHeaders,
    });
  }

  // Supabase verifies the caller's JWT before this function runs (verify_jwt=true).
  // Never accept a Gemini API key from the Android client.
  const authorization = request.headers.get("Authorization");
  if (!authorization?.startsWith("Bearer ")) {
    return Response.json({ error: "Authentification requise." }, {
      status: 401,
      headers: corsHeaders,
    });
  }

  const apiKey = Deno.env.get("GEMINI_API_KEY");
  if (!apiKey) {
    return Response.json({ error: "Le secret GEMINI_API_KEY n'est pas configuré côté serveur." }, {
      status: 503,
      headers: corsHeaders,
    });
  }

  try {
    const now = Date.now();
    const expireTime = new Date(now + 30 * 60 * 1000).toISOString();
    const newSessionExpireTime = new Date(now + 60 * 1000).toISOString();

    const googleResponse = await fetch(GEMINI_TOKEN_ENDPOINT, {
      method: "POST",
      headers: {
        "x-goog-api-key": apiKey,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({
        uses: 1,
        expireTime,
        newSessionExpireTime,
        liveConnectConstraints: {
          model: MODEL,
          config: {
            sessionResumption: {},
            responseModalities: ["AUDIO"],
          },
        },
        // Lock only the fields above; allow the Android client to supply
        // system instructions, transcription, VAD, and voice settings.
        lockAdditionalFields: [],
      }),
    });

    const responseText = await googleResponse.text();
    if (!googleResponse.ok) {
      let diagnostic = responseText.slice(0, 800);
      try {
        const parsed = JSON.parse(responseText);
        diagnostic = parsed?.error?.message ?? parsed?.error?.status ?? diagnostic;
      } catch { /* Keep the bounded response text for diagnosis. */ }
      console.error("Gemini token provisioning failed:", googleResponse.status, diagnostic);
      return Response.json({ error: "Google n'a pas pu créer le jeton vocal." }, {
        status: 502,
        headers: corsHeaders,
      });
    }

    const tokenData = JSON.parse(responseText);
    if (typeof tokenData.name !== "string" || !tokenData.name.startsWith("auth_tokens/")) {
      console.error("Gemini returned an unexpected token response.");
      return Response.json({ error: "Réponse de jeton invalide." }, {
        status: 502,
        headers: corsHeaders,
      });
    }

    return Response.json({
      token: tokenData.name,
      model: MODEL,
      expiresAt: expireTime,
      newSessionExpiresAt: newSessionExpireTime,
    }, { headers: corsHeaders });
  } catch (error) {
    console.error("Live token endpoint error:", error);
    return Response.json({ error: "Service de jeton vocal temporairement indisponible." }, {
      status: 500,
      headers: corsHeaders,
    });
  }
});
