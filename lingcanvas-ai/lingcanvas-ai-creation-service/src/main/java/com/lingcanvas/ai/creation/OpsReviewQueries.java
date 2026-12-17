package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.community.CommunityPosts;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.*;

@Service
class OpsReviewQueries {
    enum Kind { ASSET, POST }
    record Item(String id, long version, String status, String title, Instant submittedAt) {}
    record Page(List<Item> items, String nextCursor) {}
    record History(long version, String decision, String reviewerId, String publicReason, String reason, Instant at) {}
    record Detail(Item item, boolean canPreview, String publicReason, String category, List<String> tags,
                  CommunityPosts.Recipe recipe, List<History> history, boolean historyTruncated, boolean writesEnabled) {}
    record Image(String key, byte[] digest) {}
    private record DetailRow(Item item, boolean canPreview, String publicReason, String category, String recipe, String tags) {}

    private static final String ASSET_TIME = "COALESCE(a.submitted_at,a.created_at)";
    private static final String POST_TIME = "COALESCE(p.submitted_at,p.updated_at)";
    private static final String POST_SHARE = """
            p.author_listed AND a.visibility='PUBLIC' AND a.audit_status='APPROVED'
            AND a.share_token IS NOT NULL AND a.share_version=p.share_version
            """;
    private static final String POST_PREVIEW = "p.status<>'HIDDEN' AND "+POST_SHARE;
    private static final Set<String> ASSET_STATES = Set.of("PENDING","APPROVED","REJECTED","BLOCKED");
    private static final Set<String> POST_STATES = Set.of("PENDING","LIVE","REJECTED","HIDDEN","BLOCKED");
    private static final TypeReference<List<String>> TAG_LIST = new TypeReference<>() {};
    private final JdbcTemplate db;
    private final CreationHistory cursors;
    private final ObjectMapper json;

    OpsReviewQueries(JdbcTemplate db, CreationHistory cursors, ObjectMapper json) {
        this.db=db;
        this.cursors=cursors;
        this.json=json;
    }

    Page pending(long user,Kind kind,String status,String cursor,int limit) {
        boolean asset = kind==Kind.ASSET;
        if (!(asset ? ASSET_STATES : POST_STATES).contains(status)) {
            throw new ApiException(BAD_REQUEST,"INVALID_REVIEW_STATUS","请选择有效的审核状态。",null);
        }
        String scope = "ops:reviews:v1:"+kind.name()+":"+status;
        var after = cursors.position(user,scope,cursor,limit);
        String time = asset ? ASSET_TIME : POST_TIME;
        String key = asset ? "a.asset_id" : "p.post_id";
        String sql = (asset ? """
                SELECT a.asset_id,a.share_version,a.audit_status,NULL,%s FROM asset a WHERE a.audit_status=?
                """.formatted(time) : """
                SELECT p.post_id,p.revision,p.status,p.title,%s FROM community_post p JOIN asset a ON a.asset_id=p.asset_id
                 WHERE p.status=? AND (p.status NOT IN ('PENDING','LIVE') OR (%s))
                """.formatted(time,POST_SHARE));
        Object[] values = cursor==null ? new Object[]{status,limit+1}
                : new Object[]{status,after.at(),after.at(),after.id(),limit+1};
        if (cursor!=null) sql += " AND ("+time+">? OR ("+time+"=? AND "+key+">?))";
        var rows = db.query(sql+" ORDER BY "+time+","+key+" LIMIT ?",(row,n) -> item(row),values);
        if (rows.size()<=limit) return new Page(rows,null);
        Item last = rows.get(limit-1);
        return new Page(List.copyOf(rows.subList(0,limit)),cursors.cursor(user,scope,last.submittedAt().toEpochMilli(),id(last.id())));
    }

    Detail detail(Kind kind,long target,boolean writable) {
        boolean asset = kind==Kind.ASSET;
        var row = db.query(asset ? """
                SELECT a.asset_id,a.share_version,a.audit_status,NULL,COALESCE(a.submitted_at,a.created_at),
                       TRUE,m.public_reason,NULL,NULL,JSON_ARRAY()
                  FROM asset a LEFT JOIN asset_moderation m ON m.asset_id=a.asset_id
                 WHERE a.asset_id=? AND a.audit_status<>'UNREVIEWED'
                """ : """
                SELECT p.post_id,p.revision,p.status,p.title,COALESCE(p.submitted_at,p.updated_at),
                       (%s),p.public_reason,p.category,IF(%s,p.recipe_json,NULL),
                       COALESCE((SELECT JSON_ARRAYAGG(tag) FROM post_tag WHERE post_id=p.post_id),JSON_ARRAY())
                  FROM community_post p JOIN asset a ON a.asset_id=p.asset_id WHERE p.post_id=?
                """.formatted(POST_PREVIEW,POST_PREVIEW),(r,n) -> new DetailRow(item(r),r.getBoolean(6),
                r.getString(7),r.getString(8),r.getString(9),r.getString(10)),target).stream().findFirst().orElseThrow(OpsReviewQueries::missing);
        var history = db.query(asset ? """
                SELECT share_version,decision,reviewer_id,public_reason,private_note,reviewed_at
                  FROM asset_review_history WHERE asset_id=? AND share_version<? ORDER BY share_version DESC LIMIT 51
                """ : """
                SELECT revision,decision,reviewer_id,public_reason,private_note,reviewed_at
                  FROM post_review WHERE post_id=? AND revision<? ORDER BY revision DESC LIMIT 51
                """,(r,n) -> new History(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),instant(r,6)),target,row.item().version());
        boolean truncated = history.size()>50;
        return new Detail(row.item(),row.canPreview(),row.publicReason(),row.category(),tags(row.tags()),recipe(row.recipe()),
                truncated ? List.copyOf(history.subList(0,50)) : history,truncated,writable);
    }

    Image image(Kind kind,long target,long version) {
        return db.query(kind==Kind.ASSET ? """
                SELECT object_key,digest FROM asset WHERE asset_id=? AND share_version=? AND audit_status<>'UNREVIEWED'
                """ : """
                SELECT a.object_key,a.digest FROM community_post p JOIN asset a ON a.asset_id=p.asset_id
                 WHERE p.post_id=? AND p.revision=? AND (%s)
                """.formatted(POST_PREVIEW),(row,n) -> new Image(row.getString(1),row.getBytes(2)),target,version)
                .stream().findFirst().orElseThrow(() -> new ApiException(CONFLICT,"VERSION_CONFLICT",
                        "图片授权或审核版本已变更，请重新读取。",null));
    }

    private CommunityPosts.Recipe recipe(String jsonRecipe) {
        if (jsonRecipe==null) return null;
        try {
            return json.readValue(jsonRecipe,CommunityPosts.Recipe.class);
        } catch (java.io.IOException invalid) {
            throw new IllegalStateException("Could not parse proposed recipe",invalid);
        }
    }

    private List<String> tags(String raw) {
        try {
            return json.readValue(raw,TAG_LIST).stream().sorted().toList();
        } catch (java.io.IOException invalid) {
            throw new IllegalStateException("Could not parse review tags",invalid);
        }
    }

    private static Item item(ResultSet row) throws SQLException {
        return new Item(row.getString(1),row.getLong(2),row.getString(3),row.getString(4),instant(row,5));
    }

    private static Instant instant(ResultSet row,int column) throws SQLException {
        return row.getObject(column,LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }

    private static ApiException missing() {
        return new ApiException(NOT_FOUND,"REVIEW_NOT_FOUND","未找到该审核记录。",null);
    }
}
