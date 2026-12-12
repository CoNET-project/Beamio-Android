package com.beamio.app

/**
 * What the shell does with a verified offer before any ring.
 * [DECLINE_DIRECTLY]: the offer is declined with its own keys. It is not cached, does not ring and reaches no waiter.
 * [CONTINUE]: the offer keeps its existing route.
 */
internal enum class OfferRoute { DECLINE_DIRECTLY, CONTINUE }

/** A protocol 3 offer is declined directly. Every other protocol keeps its route. */
internal fun offerRouteFor(proto: Int): OfferRoute =
    if (proto == 3) OfferRoute.DECLINE_DIRECTLY else OfferRoute.CONTINUE
