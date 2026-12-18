package com.beamio.app
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.*
class ColdBannerStageTest {
 private class Probe {
  var callId="a".repeat(32); var sessionId="b".repeat(32); var lockedLayout=false
  val self="0x"+"a".repeat(40); val peer="0x"+"2".repeat(40); var active:String?=self
  val offer=JSONObject().put("callId",callId).put("sessionId",sessionId).put("from",peer).put("to",self).put("tag","@claimed")
  val slot=VoiceV4ColdOfferSlot();var now=999L;var terminal=0
  init { VerifiedCallerRegistry.remove(callId,sessionId);check(slot.offer(VoiceV4ColdOfferSlot.body(offer,self),1000L){true}) }
  private fun getString(id:Int)="generic"
  val pairs=IncomingPairRegistry().also{it.record(callId,sessionId)}
  var stale=false
  class Store(val eoa:String)
  private val BeamioChatPgpStore=object { fun load(ctx:Probe)=active?.let {Store(it)} }
  private val VoiceV4ColdOffer=object {
    fun snapshot(account:String)=slot.snapshot(account,now)?.also{if(stale)active=peer}

    fun heldOffer(context: Probe, callId: String, sessionId: String): JSONObject? {
        val account = active?.trim()?.lowercase() ?: return null
        val (body, answered) = slot.snapshot(account, now) ?: return null
        if (answered || body.opt("callId") != callId || body.opt("sessionId") != sessionId) return null
        return body.optJSONObject("offer")
    }


  }
  private val BeamioTelecomService=object {
    fun isRegisteredIncomingPair(c:String,s:String)=pairs.matches(c,s)
    fun wasVoiceV4Ended(context:Probe,c:String,s:String):Boolean {check(terminal!=4);return terminal==1}
    fun isIncomingClosed(c:String,s:String)=terminal==2
  }
  private val BeamioIncomingPushGate=object {fun endPushSeen(c:String,s:String)=terminal==3}
  fun result()=verifiedBannerTitle()
    private fun verifiedBannerTitle(): String {
        return try {
            val generic = getString(R.string.incoming_call_body)
            val primary = IncomingCallTitle.forCall(callId, sessionId)
            if (primary.isNotBlank()) {
                primary
            } else if (!lockedLayout &&
                VoiceV4Wire.id.matches(callId) &&
                VoiceV4Wire.id.matches(sessionId)
            ) {
                val account = BeamioChatPgpStore.load(this)?.eoa?.trim()?.lowercase() ?: return generic
                val (body, answered) = VoiceV4ColdOffer.snapshot(account) ?: return generic
                if (answered) return generic
                if (body.opt("to") != account || body.opt("sessionId") != sessionId) return generic
                val originalId = body.opt("callId") as? String ?: return generic
                if (!VoiceV4Wire.id.matches(originalId) || originalId == sessionId) return generic
                if (callId != originalId && callId != sessionId) return generic
                if (!BeamioTelecomService.isRegisteredIncomingPair(originalId, sessionId)) return generic
                val offer = VoiceV4ColdOffer.heldOffer(this, originalId, sessionId) ?: return generic
                val from = offer.opt("from") as? String ?: return generic
                if (offer.opt("to") != account ||
                    offer.opt("callId") != originalId ||
                    offer.opt("sessionId") != sessionId ||
                    !VoiceV4Wire.address.matches(from) ||
                    from != from.trim().lowercase() ||
                    body.opt("peerAddress") != from ||
                    BeamioTelecomService.wasVoiceV4Ended(this, originalId, sessionId) ||
                    BeamioTelecomService.isIncomingClosed(originalId, sessionId) ||
                    BeamioIncomingPushGate.endPushSeen(originalId, sessionId)
                ) return generic
                IncomingCallTitle.title(from)
            } else {
                generic
            }
        } catch (e: Exception) {
            getString(R.string.incoming_call_body)
        }
    }


 }
 private fun denied(change:Probe.()->Unit)=assertEquals("generic",Probe().apply(change).result())
 @Test fun beforeAndAfter() { val x=Probe();assertEquals("generic", IncomingCallTitle.forCall(x.callId,x.sessionId).ifBlank{"generic"});repeat(2){assertEquals("0x2222…2222",x.result())};assertEquals("",VerifiedCallerRegistry.addressFor(x.callId,x.sessionId)) }
 @Test fun registeredFirst(){val x=Probe();try{VerifiedCallerRegistry.put(x.callId,x.sessionId,x.self);assertEquals("0xaaaa…aaaa",x.result())}finally{VerifiedCallerRegistry.remove(x.callId,x.sessionId)}}
 @Test fun accountSwitch()=denied{active=peer}
 @Test fun noAccount()=denied{active=null}
 @Test fun expired()=denied{now=1000}
 @Test fun cleared()=denied{check(slot.clear(callId,sessionId))}
 @Test fun answered()=denied{check(slot.answer(callId,sessionId,active,now,false)==VoiceV4ColdOfferSlot.Answer.ACCEPTED)}
 @Test fun wrongCall()=denied{callId="c".repeat(32)}
 @Test fun wrongSession()=denied{sessionId="c".repeat(32)}
 @Test fun systemAlias(){val x=Probe();val old=x.callId;x.callId=x.sessionId;x.pairs.record(x.callId,x.sessionId);assertNotEquals(old,x.callId);assertEquals("0x2222…2222",x.result());x.pairs.remove(old);assertEquals("generic",x.result())}
 @Test fun upperAccount(){val x=Probe();x.active=" "+x.self.uppercase()+" ";x.callId=x.sessionId;assertEquals("0x2222…2222",x.result())}
 @Test fun noPair()=denied{pairs.remove(callId)}
 @Test fun wrongPair()=denied{pairs.record(callId,"d".repeat(32));callId=sessionId}
 @Test fun changedDuringRead()=denied{callId=sessionId;stale=true}
 @Test fun wrongInnerAccount()=denied{callId=sessionId;offer.put("to",peer)}
 @Test fun wrongSigner()=denied{callId=sessionId;offer.put("from",self)}
 @Test fun aliasExpired()=denied{callId=sessionId;now=1000L}
 @Test fun aliasEnded()=denied{callId=sessionId;terminal=1}
 @Test fun aliasWrongAccount()=denied{callId=sessionId;active=peer}
 @Test fun malformed()=denied{callId="!"}
 @Test fun innerCall()=denied{offer.put("callId",sessionId)}
 @Test fun innerSession()=denied{offer.put("sessionId",callId)}
 @Test fun noFromWithTag()=denied{offer.remove("from")}
 @Test fun type()=denied{offer.put("from",1)}
 @Test fun nonCanonical()=denied{offer.put("from","0x"+"A".repeat(40))}
 @Test fun ended()=denied{terminal=1}
 @Test fun closed()=denied{terminal=2}
 @Test fun endPush()=denied{terminal=3}
 @Test fun fault()=denied{terminal=4}
 @Test fun locked()=denied{lockedLayout=true}
}
