package com.beamio.app;

import network.conet.chat.nativekey.VoiceEphemeral;
import network.conet.chat.nativekey.NativePgp;
import network.conet.chat.nativekey.NativeIdentityCheck;
import network.conet.chat.nativekey.VoiceOfferDecrypt;
import network.conet.chat.passcode.IncomingCallRegistry;
import network.conet.chat.passcode.PasscodeUnlockEntry;
import network.conet.chat.passcode.SessionGeneration;
import org.json.JSONObject;
import java.util.function.BooleanSupplier;

/** Test adapter for the SDK's Kotlin-internal JVM entry points. */
final class VoiceV4LoopbackSdk {
    private final IncomingCallRegistry calls;
    private final String account;

    VoiceV4LoopbackSdk(String account, BooleanSupplier loaded) {
        this.account = account;
        calls = new IncomingCallRegistry(new SessionGeneration(),
            owner -> account.equals(owner) ? loaded.getAsBoolean() : null);
    }

    boolean bind(String callId, String account) {
        return calls.incomingCallBind(callId, account);
    }

    String authorize(String callId, String account) {
        return calls.incomingCallAuthorizeAnswer(callId, account);
    }

    void unbind(String callId) {
        calls.incomingCallUnbind(callId);
    }

    boolean admitsPasscode(JSONObject fields) {
        return PasscodeUnlockEntry.INSTANCE.admit(fields, account, calls, true)
            instanceof PasscodeUnlockEntry.Admission.Pass;
    }

    JSONObject identity(String requested, boolean loaded) throws org.json.JSONException {
        NativeIdentityCheck.Answer answer = NativeIdentityCheck.INSTANCE.answer(
            new JSONObject().put("eoa", requested), loaded ? account : null);
        if (answer instanceof NativeIdentityCheck.Answer.Match) {
            NativeIdentityCheck.Answer.Match match = (NativeIdentityCheck.Answer.Match) answer;
            return new JSONObject().put("ok", true).put("match", match.getMatch());
        }
        return new JSONObject().put("ok", false).put("error",
            ((NativeIdentityCheck.Answer.Refused) answer).getCode());
    }

    JSONObject prepare(String role, String sid) {
        return VoiceEphemeral.INSTANCE.prepareForAccount(account, role, sid, true);
    }

    JSONObject tempSig(String sid, String text) {
        return VoiceEphemeral.INSTANCE.tempSig(sid, text);
    }

    JSONObject decrypt(String sid, String armor) {
        return VoiceEphemeral.INSTANCE.decryptInner(sid, armor);
    }

    void forget(String sid) {
        VoiceEphemeral.INSTANCE.forgetForAccount(account, sid);
    }

    static boolean holds(String sid) {
        return VoiceEphemeral.INSTANCE.isAccountBoundSid(sid);
    }

    static String decryptEnvelope(String privateArmor, String cipher) {
        NativePgp.Secret key = NativePgp.INSTANCE.parseSecret(privateArmor);
        return key == null ? null : NativePgp.INSTANCE.decryptMessage(key, "", cipher).getValue();
    }

    static VoiceOfferDecrypt.V4Result verifyFetchedOffer(String privateArmor, String cipher, String account, long now) {
        NativePgp.Secret key = NativePgp.INSTANCE.parseSecret(privateArmor);
        VoiceOfferDecrypt helper = VoiceOfferDecrypt.INSTANCE;
        return helper.verifyV4$chat(helper.decryptVoiceOfferWith$chat(cipher,
            armor -> NativePgp.INSTANCE.decryptMessage(key, "", armor)), account, now);
    }
}
