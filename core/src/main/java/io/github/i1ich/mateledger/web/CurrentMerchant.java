package io.github.i1ich.mateledger.web;

/** Request attribute holding the authenticated merchant's id (a {@link java.util.UUID}). */
public final class CurrentMerchant {

    public static final String ATTRIBUTE = "mateledger.merchantId";

    private CurrentMerchant() {
    }
}
