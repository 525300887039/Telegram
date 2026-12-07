package org.telegram.messenger;

import static org.telegram.messenger.LocaleController.formatString;
import static org.telegram.messenger.LocaleController.getString;

import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.util.Base64;

import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.tgnet.tl.TL_wallet;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Text helpers of the upstream wallet / on-chain gift UI (org.telegram.ui.Wallet, org.telegram.ui.Gifts), which the
 * standalone client does not ship. Only what messenger-layer code needs to render service messages, notifications
 * and TON address entities lives here; it mirrors upstream 13.4.4.
 */
public final class WalletTextCompat {

    private WalletTextCompat() {
    }

    private static final long TWO_DECIMAL_THRESHOLD = 1_000_000_000L / 100;
    private static DecimalFormat gramsFormat;
    private static DecimalFormat tonFormat;

    // ---------- GramWallet ----------

    public static String formatGrams(long amount) {
        if (amount > -TWO_DECIMAL_THRESHOLD && amount < TWO_DECIMAL_THRESHOLD) {
            return formatTon(amount);
        }
        if (gramsFormat == null) {
            gramsFormat = new DecimalFormat("0.##", new DecimalFormatSymbols(Locale.US));
        }
        return gramsFormat.format(amount / 1_000_000_000.0);
    }

    private static String formatTon(long ton) {
        if (tonFormat == null) {
            tonFormat = new DecimalFormat("0.####", new DecimalFormatSymbols(Locale.US));
        }
        if (ton % 1_000_000_000 != 0) {
            return tonFormat.format(ton / 1_000_000_000.0);
        }
        return (ton < 0 ? "-" : "") + LocaleController.formatNumber(Math.abs(ton / 1_000_000_000L), ',');
    }

    public static CharSequence formatGramsWithUnit(long amount) {
        final String number = formatGrams(amount).replace('–', '-');
        String template = getString(R.string.Grams_other);
        if (number.indexOf('.') < 0) {
            try {
                final long integer = Long.parseLong(number);
                final int plural = integer >= -Integer.MAX_VALUE && integer <= Integer.MAX_VALUE ? (int) Math.abs(integer) : (int) (100 + Math.abs(integer % 100));
                template = LocaleController.getPluralString("Grams", plural);
            } catch (NumberFormatException ignored) {
            }
        }
        return AndroidUtilities.replaceCharSequence("%1$s", template, number);
    }

    // ---------- CurrenciesController ----------

    public static String capitalizeFirstLetter(String value, Locale locale) {
        if (TextUtils.isEmpty(value)) {
            return value;
        }
        for (int offset = 0; offset < value.length(); ) {
            final int codePoint = value.codePointAt(offset);
            final int nextOffset = offset + Character.charCount(codePoint);
            if (Character.isLetter(codePoint)) {
                return value.substring(0, offset)
                        + value.substring(offset, nextOffset).toUpperCase(locale)
                        + value.substring(nextOffset);
            }
            offset = nextOffset;
        }
        return value;
    }

    // ---------- OnchainGiftTransaction ----------

    public static String counterpartyOf(TL_wallet.WalletOnchainGiftAction action) {
        if (action instanceof TL_wallet.walletOnchainGiftActionOfferCreate) return ((TL_wallet.walletOnchainGiftActionOfferCreate) action).counterparty_address;
        if (action instanceof TL_wallet.walletOnchainGiftActionOfferAccept) return ((TL_wallet.walletOnchainGiftActionOfferAccept) action).counterparty_address;
        if (action instanceof TL_wallet.walletOnchainGiftActionOfferCancel) return ((TL_wallet.walletOnchainGiftActionOfferCancel) action).counterparty_address;
        if (action instanceof TL_wallet.walletOnchainGiftActionOfferDecline) return ((TL_wallet.walletOnchainGiftActionOfferDecline) action).counterparty_address;
        if (action instanceof TL_wallet.walletOnchainGiftActionOfferExpire) return ((TL_wallet.walletOnchainGiftActionOfferExpire) action).counterparty_address;
        return null;
    }

    // ---------- WalletEngine2.isValidAddress (pure Java; upstream calls the wallet engine) ----------

    private static final Pattern RAW_ADDRESS = Pattern.compile("^-?[0-9]+:[0-9a-fA-F]{64}$");

    /** User-friendly (base64 / base64url, 48 chars, CRC16-XMODEM) or raw "workchain:hex" TON address. */
    public static boolean isValidAddress(String address) {
        if (address == null || address.isEmpty()) {
            return false;
        }
        if (RAW_ADDRESS.matcher(address).matches()) {
            return true;
        }
        if (address.length() != 48) {
            return false;
        }
        final byte[] data;
        try {
            data = Base64.decode(address.replace('-', '+').replace('_', '/'), Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (data == null || data.length != 36) {
            return false;
        }
        final int tag = data[0] & 0xff;
        if ((tag & 0x7f) != 0x11 && (tag & 0x7f) != 0x51) {
            return false;
        }
        final int workchain = data[1];
        if (workchain != 0 && workchain != -1) {
            return false;
        }
        final int crc = crc16(data, 34);
        return ((crc >> 8) & 0xff) == (data[34] & 0xff) && (crc & 0xff) == (data[35] & 0xff);
    }

    private static int crc16(byte[] data, int length) {
        int crc = 0;
        for (int i = 0; i < length; i++) {
            crc ^= (data[i] & 0xff) << 8;
            for (int b = 0; b < 8; b++) {
                crc = (crc & 0x8000) != 0 ? ((crc << 1) ^ 0x1021) : (crc << 1);
                crc &= 0xffff;
            }
        }
        return crc;
    }

    // ---------- OnchainGiftOffers (texts only) ----------

    private static String giftName(TL_stars.StarGift gift) {
        return gift.title + " #" + LocaleController.formatNumber(gift.num, ',');
    }

    private static String gramText(long nano) {
        return LocaleController.formatString(R.string.GiftOnchainGramAmount, formatGrams(nano));
    }

    private static String nbsp(String s) {
        return s == null ? null : s.replace(' ', ' ');
    }

    public static boolean isOnchainOfferResolution(TLRPC.Message message) {
        return message != null && message.action instanceof TLRPC.TL_messageActionStarGiftOnchainOffer
            && message.reply_to != null && message.reply_to.reply_to_msg_id != 0;
    }

    public static CharSequence onchainOfferSummaryText(TLRPC.TL_messageActionStarGiftOnchainOffer action) {
        final String giftName = nbsp(action.gift != null ? giftName(action.gift) : "");
        final String amount = nbsp(gramText(action.amount));
        final boolean accepted = action.accepted || action.settled;
        if (action.buyer) {
            if (accepted) return AndroidUtilities.replaceTags(formatString(R.string.GiftOnchainOfferNoteAccepted, amount, giftName));
            if (action.declined) return AndroidUtilities.replaceTags(formatString(R.string.GiftOnchainOfferNoteDeclined, amount, giftName));
            if (action.cancelled) return AndroidUtilities.replaceTags(formatString(R.string.GiftOnchainOfferNoteWithdrawn, amount, giftName));
        } else if (accepted) {
            return AndroidUtilities.replaceTags(formatString(R.string.GiftOnchainOfferNoteYouSold, giftName, amount));
        }
        final int summary = action.declined ? R.string.GiftOnchainOfferSummaryYouDeclined :
            action.cancelled ? R.string.GiftOnchainOfferSummaryWithdrawn :
            action.expired ? (action.buyer ? R.string.GiftOnchainOfferSummaryYourExpired : R.string.GiftOnchainOfferSummaryExpired) : 0;
        if (summary == 0) {
            // standalone: no USD rate source, so the card text without the USD part
            return AndroidUtilities.replaceTags(action.buyer ?
                formatString(R.string.GiftOnchainOfferOut, amount, giftName) :
                formatString(R.string.GiftOnchainOfferInNoUsd, amount, giftName));
        }
        return AndroidUtilities.replaceTags(formatString(summary, amount, giftName));
    }

    public static CharSequence onchainOfferResolutionText(TLRPC.TL_messageActionStarGiftOnchainOffer action) {
        final ArrayList<CharSequence> notes = new ArrayList<>();
        final String giftName = nbsp(action.gift != null ? giftName(action.gift) : "");
        final String amount = nbsp(gramText(action.amount));
        final boolean accepted = action.accepted || action.settled;
        if (action.buyer) {
            if (accepted) {
                notes.add(AndroidUtilities.replaceTags(formatString(R.string.GiftOnchainOfferNoteAccepted, amount, giftName)));
            } else if (action.declined) {
                notes.add(AndroidUtilities.replaceTags(formatString(R.string.GiftOnchainOfferNoteDeclined, amount, giftName)));
            } else if (action.cancelled) {
                notes.add(AndroidUtilities.replaceTags(formatString(R.string.GiftOnchainOfferNoteWithdrawn, amount, giftName)));
            }
            if (!accepted && (action.flags & TLObject.FLAG_4) != 0) {
                notes.add(AndroidUtilities.replaceTags(formatString(R.string.GiftOnchainOfferNoteRefunded, nbsp(gramText(action.buyer_refund)))));
            }
            if (action.cancelled && (action.flags & TLObject.FLAG_5) != 0 && action.fine > 0) {
                notes.add(AndroidUtilities.replaceTags(formatString(R.string.GiftOnchainOfferNoteFine, nbsp(gramText(action.fine)))));
            }
        } else {
            if (accepted) {
                notes.add(getString(R.string.GiftOnchainOfferNoteYouAccepted));
                notes.add(AndroidUtilities.replaceTags(formatString(R.string.GiftOnchainOfferNoteYouSold, giftName, amount)));
            } else if (action.declined) {
                notes.add(getString(R.string.GiftOnchainOfferNoteYouDeclined));
            }
        }
        if (notes.isEmpty()) {
            return onchainOfferSummaryText(action);
        }
        final SpannableStringBuilder sb = new SpannableStringBuilder();
        for (int i = 0; i < notes.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(notes.get(i));
        }
        return sb;
    }
}
