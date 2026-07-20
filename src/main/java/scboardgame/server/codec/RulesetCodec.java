package scboardgame.server.codec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.state.Ruleset;
import engine.state.Variant;
import org.pcollections.HashTreePSet;
import org.pcollections.PSet;

/**
 * A small, hand-written {@link Ruleset} codec, used by S6's {@code DurableJournal} header and
 * {@code bootstrap.AdminHandlers}' {@code POST /admin/bootstrap} request. Not routed through the
 * generic {@link IdCodec}/{@link OutboundJson} reflection machinery: {@link IdCodec}'s decode side
 * reconstructs a {@code Collection} component generically as a plain {@code LinkedHashSet}/{@code
 * ArrayList}, which is not assignable to {@code Ruleset}'s {@code PSet<Variant> variants} component
 * — the canonical constructor invocation would throw. {@code Ruleset} has exactly two fields, so a
 * small dedicated codec is simpler and safer than teaching the generic reconstructor about
 * {@code org.pcollections} persistent collection types for this one call site.
 */
public final class RulesetCodec {

    private static final String BROOD_WAR_KEY = "broodWar";
    private static final String VARIANTS_KEY = "variants";

    private RulesetCodec() {
    }

    /** {@code {"broodWar": <bool>, "variants": ["<Variant name>", ...]}}. */
    public static ObjectNode encode(Ruleset ruleset) {
        ObjectNode node = OutboundJson.mapper().createObjectNode();
        node.put(BROOD_WAR_KEY, ruleset.broodWar());
        ArrayNode variants = node.putArray(VARIANTS_KEY);
        for (Variant variant : ruleset.variants()) {
            variants.add(variant.name());
        }
        return node;
    }

    /** The strict inverse of {@link #encode(Ruleset)}; throws {@link DecodeError} on any malformed input. */
    public static Ruleset decode(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new DecodeError("a ruleset must be a JSON object");
        }
        JsonNode broodWarNode = node.get(BROOD_WAR_KEY);
        if (broodWarNode == null || !broodWarNode.isBoolean()) {
            throw new DecodeError("ruleset." + BROOD_WAR_KEY + " must be a boolean");
        }
        JsonNode variantsNode = node.get(VARIANTS_KEY);
        if (variantsNode == null || !variantsNode.isArray()) {
            throw new DecodeError("ruleset." + VARIANTS_KEY + " must be an array");
        }
        PSet<Variant> variants = HashTreePSet.empty();
        for (JsonNode variantNode : variantsNode) {
            if (!variantNode.isTextual()) {
                throw new DecodeError("each ruleset variant must be a string");
            }
            variants = variants.plus(parseVariant(variantNode.textValue()));
        }
        return new Ruleset(broodWarNode.booleanValue(), variants);
    }

    private static Variant parseVariant(String name) {
        for (Variant variant : Variant.values()) {
            if (variant.name().equals(name)) {
                return variant;
            }
        }
        throw new DecodeError("\"" + name + "\" is not a known Variant");
    }
}
