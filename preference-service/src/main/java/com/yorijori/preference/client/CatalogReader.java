package com.yorijori.preference.client;

import static com.yorijori.preference.domain.CatalogRelease.*;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.common.security.ServiceRequestAuth;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
@RequiredArgsConstructor
public class CatalogReader {
    private final CatalogSnapshotApi api;
    private final ServiceRequestAuth auth;

    private String key() {
        var headers=new HttpHeaders();
        auth.setInternalKey(headers);
        return headers.getFirst(ServiceRequestAuth.INTERNAL_HEADER);
    }

    private JsonNode data(ApiResponse<JsonNode> result) {
        check(result!=null && result.success() && result.data()!=null && result.data().isObject(),"catalog response");
        return result.data();
    }

    public JsonNode first(String version,String hash) {
        return data(api.snapshot(key(),version==null ? Map.of("size","500")
                : Map.of("knownVersion",version,"knownManifestHash",hash)));
    }

    public List<JsonNode> items(JsonNode first) {
        var version=required(first,"catalogVersion");
        var manifest=first.path("manifest");
        long count=manifest.path("itemCount").asLong(-1);
        check(count>0 && count<=Integer.MAX_VALUE,"item count");
        var result=new ArrayList<JsonNode>();
        var seen=new HashSet<String>();
        JsonNode page=first;
        while (true) {
            check("AVAILABLE".equals(required(page,"status")) && version.equals(required(page,"catalogVersion"))
                    && manifest.equals(page.path("manifest")),"mixed release");
            var rows=page.path("items");
            check(rows.isArray() && !rows.isEmpty() && rows.size()<=500,"page");
            rows.forEach(result::add);
            if (page.path("nextCursor").isNull()) {
                check(result.size()==count,"partial release");
                return result;
            }
            String cursor=required(page,"nextCursor");
            check(result.size()<count && seen.add(cursor),"cursor loop");
            page=data(api.snapshot(key(),Map.of("cursor",cursor)));
        }
    }

    public Map<String,JsonNode> copies() {
        Map<String,JsonNode> result=new HashMap<>();
        Map<String,String> query=Map.of("size","500");
        var seen=new HashSet<String>();
        while (true) {
            var page=data(api.copies(key(),query));
            var rows=page.path("items");
            check(rows.isArray() && rows.size()<=500 && page.path("hasNext").isBoolean(),"copy page");
            for (var row:rows) {
                check(result.put(required(row,"productId"),row)==null,"duplicate copy");
            }
            if (!page.get("hasNext").asBoolean()) return Map.copyOf(result);
            String cursor=required(page,"nextCursor");
            check(!rows.isEmpty() && seen.add(cursor),"copy cursor");
            query=Map.of("cursor",cursor);
        }
    }

    public Map<String,JsonNode> display(List<String> ids) {
        var page=data(api.display(key(),new CatalogSnapshotApi.DisplayRequest(ids)));
        check(page.path("items").isArray() && page.path("missingProductIds").isArray()
                && page.get("missingProductIds").isEmpty(),"display missing");
        Map<String,JsonNode> result=new HashMap<>();
        for (var item:page.get("items")) {
            check(result.put(required(item,"productId"),item)==null,"duplicate display");
        }
        check(result.keySet().equals(Set.copyOf(ids)),"display mismatch");
        return result;
    }
}
