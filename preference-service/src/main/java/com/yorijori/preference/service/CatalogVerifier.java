package com.yorijori.preference.service;

import static com.yorijori.preference.domain.CatalogRelease.*;
import com.yorijori.preference.domain.CatalogRelease;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;
import org.erdtman.jcs.JsonCanonicalizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
public class CatalogVerifier {
    private static final Pattern INGREDIENT_RELEASE=Pattern.compile(CatalogRelease.INGREDIENT_RELEASE);
    private final JsonMapper json;
    private final String dictionary;
    private final String safety;
    private final String file;
    private final String digest;

    public CatalogVerifier(JsonMapper json,
            @Value("${preference.home.approved-dictionary:}") String dictionary,
            @Value("${preference.home.approved-safety-metadata:}") String safety,
            @Value("${preference.snapshot.dictionary-file:}") String file,
            @Value("${preference.snapshot.dictionary-sha256:}") String digest) {
        this.json=json;
        this.dictionary=dictionary;
        this.safety=safety;
        this.file=file;
        this.digest=digest;
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static int compareIds(String left, String right) {
        return Arrays.compareUnsigned(left.getBytes(StandardCharsets.UTF_8),right.getBytes(StandardCharsets.UTF_8));
    }

    private Map<String,Definition> definitions(JsonNode manifest) throws IOException {
        check(required(manifest,"dictionaryVersion").equals(dictionary)
                && required(manifest,"dictionaryContentSha256").equals(digest) && !file.isBlank(), "dictionary approval");
        byte[] bytes = Files.readAllBytes(Path.of(file));
        check(sha256(bytes).equals(digest), "dictionary hash");
        var rows=json.readTree(bytes);
        check(rows.isArray() && !rows.isEmpty(),"dictionary format");
        Map<String,Definition> result=new HashMap<>();
        for (var row:rows) {
            var id=row.path("id");
            check((id.isString() || id.isIntegralNumber()) && !id.asString().isBlank()
                    && row.path("match_eligible").isBoolean(),"attribute definition");
            var definition=new Definition(required(row,"scope"),required(row,"kind"),
                    required(row,"value"),row.get("match_eligible").asBoolean());
            check(result.put(id.asString(),definition)==null,"duplicate definition");
        }
        return Map.copyOf(result);
    }

    CatalogRelease verify(String version, JsonNode manifest, List<JsonNode> items) throws IOException {
        check(!items.isEmpty() && manifest.path("itemCount").isIntegralNumber()
                && manifest.get("itemCount").asLong()==items.size(),"item count");
        check("home-category-v1.0".equals(required(manifest,"mappingVersion")),"mapping");
        required(manifest,"popularityVersion");
        var hash=required(manifest,"manifestHash");
        check(hash.equals(sha256(new JsonCanonicalizer(json.writeValueAsString(items)).getEncodedUTF8())),"manifest hash");
        var definitions=definitions(manifest);
        var names=new HashMap<String,String>();
        String previous="";
        for (var item:items) {
            String id=required(item,"productId");
            check(compareIds(previous,id)<0 && !item.has("catalogVersion"),"order or duplicate");
            previous=id;
            check(required(item,"productVersion").matches("0|[1-9][0-9]*"),"revision");
            String category=required(item,"categoryId");
            String name=required(item,"categoryName");
            check(category.equals(required(item,"homeCategoryId")) && !"ALL".equals(category)
                    && category.length()<=64 && name.equals(names.computeIfAbsent(category,k->name)), "category");
            check(item.path("recommendable").isBoolean()
                    && Set.of("ON_SALE","SOLD_OUT","UNKNOWN").contains(required(item,"saleStatus")), "sale");
            var score=item.path("popularityScore");
            check(score.isNull() || score.isNumber() && score.asDouble()>=0 && score.asDouble()<=100,"popularity");
            check("KRW".equals(required(item.path("price"),"currency")),"currency");
            var price=item.at("/price/amount");
            boolean candidate=item.get("recommendable").asBoolean();
            check(price.isNull() && !candidate || price.isIntegralNumber() && price.asLong()>=(candidate ? 1 : 0),"price");
            check(!candidate || "ON_SALE".equals(item.get("saleStatus").asString()),"sale eligibility");
            for (String attr:ids(item,"attributeIds")) {
                check(definitions.containsKey(attr) && definitions.get(attr).eligible(),"attribute");
            }
            verifySafety(item);
        }
        return new CatalogRelease(version,hash,dictionary,ingredientRelease(manifest),definitions,List.copyOf(items));
    }

    // 유효한 재료판이 없으면 상품서비스가 필드를 생략한다. 값이 있으면 형식까지 맞아야 한다.
    private static String ingredientRelease(JsonNode manifest) {
        if (!manifest.hasNonNull("ingredientReleaseVersion")) return null;
        String release=required(manifest,"ingredientReleaseVersion");
        check(INGREDIENT_RELEASE.matcher(release).matches(),"ingredient release");
        return release;
    }

    private void verifySafety(JsonNode item) {
        check(required(item,"safetyMetadataVersion").equals(safety),"safety version");
        var states=Set.of("COMPLETE","INCOMPLETE");
        check(states.contains(required(item,"ingredientInfoStatus"))
                && states.contains(required(item,"safetyInfoStatus")),"safety status");
        var ingredients=ids(item,"ingredientIds");
        check(ingredients.isEmpty() || "COMPLETE".equals(item.get("ingredientInfoStatus").asString()),"ingredients");
        var codes=ids(item,"allergenIds");
        check(item.path("allergens").isArray(),"allergens");
        var union=new HashSet<String>();
        for (var detail:item.get("allergens")) {
            union.add(required(detail,"allergenCode"));
            check(Set.of("CONTAINS","MAY_CONTAIN").contains(required(detail,"relationType")),"relation");
            if ("COMPLETE".equals(item.get("safetyInfoStatus").asString())) {
                check("VERIFIED".equals(required(detail,"verificationStatus")),"verification");
            }
        }
        check(codes.equals(union) && (!codes.isEmpty() || !"COMPLETE".equals(item.get("safetyInfoStatus").asString())),
                "allergen evidence");
    }

    private Set<String> ids(JsonNode item,String key) {
        check(item.path(key).isArray(),key);
        var ids=new HashSet<String>();
        for (var id:item.get(key)) check(id.isString() && !id.asString().isBlank() && ids.add(id.asString()),key);
        return ids;
    }
}
