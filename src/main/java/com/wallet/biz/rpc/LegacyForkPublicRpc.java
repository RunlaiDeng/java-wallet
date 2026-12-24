package com.wallet.biz.rpc;

import java.io.InputStream;
import java.net.MalformedURLException;
import java.util.List;
import java.util.Locale;
import org.bitcoinj.core.Base58;
import org.consenlabs.tokencore.wallet.address.BitcoinCashAddress;
import wf.bitcoin.javabitcoindrpcclient.BitcoinJSONRPCClient;
import wf.bitcoin.javabitcoindrpcclient.BitcoindRpcClient.TxInput;
import wf.bitcoin.javabitcoindrpcclient.GenericRpcException;

/**
 * BCH/BSV's configured node may receive only the public read and address-import
 * operations this wallet already uses. Signing or private-key operations must
 * never reach the RPC dependency's parameter serialization or exception logs.
 */
public abstract class LegacyForkPublicRpc extends BitcoinJSONRPCClient {
    private static final String BLOCKED =
        "BCH/BSV remote signing and unapproved node operations are disabled";
    private final boolean cashAddress;

    protected LegacyForkPublicRpc(String url, boolean cashAddress) throws MalformedURLException {
        super(url);
        this.cashAddress = cashAddress;
    }

    // Both original overloads stay callable, but fail before handling any arguments.
    @Override
    public final String signRawTransaction(String hex, List<? extends TxInput> inputs, List<String> privateKeys) {
        throw blocked();
    }

    public final String signRawTransaction(String hex, List<String> privateKeys) {
        throw blocked();
    }

    @Override
    public final Object query(String method, Object... params) {
        requirePublicRequest(method, params);
        return super.query(method, params);
    }

    @Override
    public final InputStream queryForStream(String method, Object... params) {
        requirePublicRequest(method, params);
        return super.queryForStream(method, params);
    }

    // BatchParam is package-private in pinned 1.2.4; the erased List
    // signature deliberately overrides this third transport entry. The
    // wallet's BCH/BSV paths use single reads only, so reject all batches.
    @Override
    @SuppressWarnings("rawtypes")
    public final Object batchQuery(String method, List params) {
        throw blocked();
    }

    private void requirePublicRequest(String method, Object[] params) {
        if (method == null || params == null) throw blocked();
        final boolean allowed;
        try {
            allowed = switch (method) {
            case "getblockcount" -> params.length == 0;
            case "getblockhash" -> params.length == 1 && uint(params[0]);
            case "getblock" -> params.length == 1 && hash(params[0]);
            case "getrawtransaction" -> params.length == 2 && hash(params[0]) && Integer.valueOf(1).equals(params[1]);
            case "estimatesmartfee" -> params.length == 1 && uint(params[0]) && (int) params[0] > 0;
            case "listunspent" -> params.length == 3 && uint(params[0]) && uint(params[1]) &&
                (int) params[0] <= (int) params[1] && params[2] instanceof String[] addresses &&
                addresses.length == 1 && publicAddress(addresses[0]);
            case "importaddress" -> params.length == 3 && publicAddress(params[0]) &&
                "wallet".equals(params[1]) && Boolean.FALSE.equals(params[2]);
                default -> false;
            };
        } catch (RuntimeException ignored) {
            // Validation exceptions must never echo supplied text.
            throw blocked();
        }
        if (!allowed) throw blocked();
    }

    private static boolean uint(Object value) {
        return value instanceof Integer i && i >= 0;
    }

    private static boolean hash(Object value) {
        return value instanceof String s && s.matches("[0-9a-fA-F]{64}");
    }

    private boolean publicAddress(Object value) {
        if (!(value instanceof String address) || address.length() > 73) return false;
        // Existing BCH/BSV HSM address paths use BTC-family checked Base58.
        // Validate address payload length/version, not just prefix spelling.
        if (address.length() >= 26 && address.length() <= 35) {
            try {
                byte[] body = Base58.decodeChecked(address);
                if (body.length == 21 && (body[0] == 0 || body[0] == 5 ||
                    (body[0] & 255) == 111 || (body[0] & 255) == 196)) return true;
            } catch (IllegalArgumentException ignored) { }
        }
        if (!cashAddress) return false;
        // Accept ordinary checked CashAddr spellings on BCH, including legacy
        // prefixless display, without changing what is sent to the node.
        // Address syntax is not chain/funding/ownership proof.
        String lower = address.toLowerCase(Locale.ROOT);
        if (!address.equals(lower) && !address.equals(address.toUpperCase(Locale.ROOT))) return false;
        String[] prefixes = {"bitcoincash", "bchtest", "bchreg"};
        BitcoinCashAddress.Network[] networks = {
            BitcoinCashAddress.Network.MAINNET, BitcoinCashAddress.Network.TESTNET, BitcoinCashAddress.Network.REGTEST
        };
        for (int i = 0; i < networks.length; i++) {
            String candidate = lower.indexOf(':') < 0 ? prefixes[i] + ":" + lower : lower;
            try {
                BitcoinCashAddress.decode(networks[i], candidate);
                return true;
            } catch (IllegalArgumentException ignored) { }
        }
        return false;
    }

    private static GenericRpcException blocked() {
        // Never include method, endpoint, parameters, response, or original exception.
        return new GenericRpcException(BLOCKED);
    }
}
