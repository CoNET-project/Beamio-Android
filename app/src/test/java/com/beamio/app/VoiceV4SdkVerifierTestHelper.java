package com.beamio.app;

import kotlin.Unit;
import network.conet.chat.VoiceV4AcceptFactory;
import network.conet.chat.VoiceV4NativePayload;
import network.conet.chat.VoiceV4RelaySession;
import network.conet.chat.VoiceV4WireVerifier;
import org.json.JSONObject;

/**
 * SDK internal overloads/JVM descriptors: VoiceV4RelaySession.Companion.open$chat(JSONObject, JSONObject, String, long, VoiceV4WireVerifier); VoiceV4AcceptFactory.verifyReceived$chat(JSONObject, JSONObject, JSONObject, String, long, VoiceV4WireVerifier); VoiceV4NativePayload.matchesOutgoing$chat(JSONObject, JSONObject, String, long, VoiceV4WireVerifier); VoiceV4NativePayload.matchesIncoming$chat(JSONObject, JSONObject, String, long, VoiceV4WireVerifier).
 * VoiceV4WireVerifier(Function0, Function0, Function2)
 */
final class VoiceV4SdkVerifierTestHelper {
    private VoiceV4SdkVerifierTestHelper() {}

    private static VoiceV4WireVerifier verifier() {
        return new VoiceV4WireVerifier(
                () -> VoiceV4RelayTestFixtures.INSTANCE.getNodes(),
                () -> Unit.INSTANCE,
                (localEoa, peerEoa) -> VoiceV4RelayTestFixtures.INSTANCE.getMailboxKeyIds());
    }

    static VoiceV4RelaySession openRelaySession(JSONObject offer, JSONObject accept, String localEoa, long nowMs) {
        return VoiceV4RelaySession.Companion.open$chat(offer, accept, localEoa, nowMs, verifier());
    }

    static String verifyReceived(JSONObject offer, JSONObject bridgeOffer, JSONObject accept, String localEoa, long nowMs) {
        return VoiceV4AcceptFactory.INSTANCE.verifyReceived$chat(offer, bridgeOffer, accept, localEoa, nowMs, verifier());
    }

    static boolean matchesOutgoing(JSONObject payload, JSONObject offer, String localEoa, long nowMs) {
        return VoiceV4NativePayload.INSTANCE.matchesOutgoing$chat(payload, offer, localEoa, nowMs, verifier());
    }

    static boolean matchesIncoming(JSONObject payload, JSONObject offer, String localEoa, long nowMs) {
        return VoiceV4NativePayload.INSTANCE.matchesIncoming$chat(payload, offer, localEoa, nowMs, verifier());
    }
}
