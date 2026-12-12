package demo;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
@RestController
@RequestMapping("/api")
public class VolunteerApplication {
    private final JdbcTemplate db;

    public VolunteerApplication(JdbcTemplate db) { this.db = db; }
    public static void main(String[] args) { SpringApplication.run(VolunteerApplication.class, args); }

    @GetMapping("/{collection}")
    public List<Map<String, Object>> list(@PathVariable String collection, @RequestParam(required=false) Long volunteer) {
        return switch (collection) {
            case "volunteers", "activities", "goods" -> db.queryForList("SELECT * FROM " + collection + " ORDER BY id DESC");
            case "posts" -> db.queryForList("SELECT p.*, v.nickname FROM posts p JOIN volunteers v ON p.volunteer_id=v.id ORDER BY p.id DESC");
            case "attendance" -> db.queryForList("""
                SELECT a.*, x.title FROM attendance a JOIN activities x ON a.activity_id=x.id
                WHERE a.volunteer_id=? ORDER BY a.id DESC
                """, volunteer);
            case "redemptions" -> db.queryForList("""
                SELECT r.*, g.title FROM redemptions r JOIN goods g ON r.good_id=g.id
                WHERE r.volunteer_id=? ORDER BY r.id DESC
                """, volunteer);
            case "favorites" -> db.queryForList("SELECT kind,target_id FROM favorites WHERE volunteer_id=? ORDER BY kind,target_id", volunteer);
            default -> throw error(HttpStatus.NOT_FOUND, "模块不存在");
        };
    }

    record Certification(String nickname, String evidence) {}
    record Review(Boolean approved, String opinion) {}
    record Activity(String title, String content, String location, String eventOn) {}
    record Good(String title, int cost, int stock) {}
    record Post(long volunteer, String title, String content) {}
    record Checkpoint(String note) {}
    record Comment(long volunteer, String content) {}

    @PostMapping("/volunteers")
    @ResponseStatus(HttpStatus.CREATED)
    public void certify(@RequestBody Certification input) {
        db.update("INSERT INTO volunteers (nickname,evidence) VALUES (?,?)",
            required(input.nickname(), "昵称", 80), required(input.evidence(), "认证说明", 500));
    }

    @PutMapping("/volunteers/{id}")
    public void reapply(@PathVariable long id, @RequestBody Certification input) {
        if (db.update("UPDATE volunteers SET evidence=?,status='PENDING',opinion=NULL WHERE id=? AND status='REJECTED'",
            required(input.evidence(), "认证说明", 500), id) == 0) conflict("仅已驳回的认证可重新提交");
    }

    @PostMapping("/volunteers/{id}/review")
    public void review(@PathVariable long id, @RequestBody Review input) {
        if (input.approved() == null) throw error(HttpStatus.BAD_REQUEST, "请填写认证结论");
        if (db.update("UPDATE volunteers SET status=?,opinion=? WHERE id=? AND status='PENDING'",
            input.approved() ? "APPROVED" : "REJECTED", required(input.opinion(), "审核意见", 500), id) == 0) {
            conflict("认证不存在或已处理");
        }
    }

    @PostMapping("/activities")
    @ResponseStatus(HttpStatus.CREATED)
    public void addActivity(@RequestBody Activity input) {
        LocalDate date;
        try {
            date = LocalDate.parse(required(input.eventOn(), "活动日期", 10));
        } catch (DateTimeParseException failure) {
            throw error(HttpStatus.BAD_REQUEST, "活动日期无效");
        }
        db.update("INSERT INTO activities (title,content,location,event_on) VALUES (?,?,?,?)",
            required(input.title(), "活动名称", 120), required(input.content(), "活动说明", 2000),
            required(input.location(), "活动地点", 120), date);
    }

    @PostMapping("/activities/{id}/join")
    @ResponseStatus(HttpStatus.CREATED)
    public void join(@PathVariable long id, @RequestParam long volunteer) {
        approved(volunteer);
        exists("activities", id);
        db.update("INSERT INTO attendance (volunteer_id,activity_id) VALUES (?,?)", volunteer, id);
    }

    @PostMapping("/activities/{id}/attendance/{action}")
    @Transactional
    public void attendance(@PathVariable long id, @PathVariable String action, @RequestParam long volunteer,
                           @RequestBody(required=false) Checkpoint input) {
        approved(volunteer);
        int changed = switch (action) {
            case "checkin" -> db.update("""
                UPDATE attendance SET stage=1,checkin_at=CURRENT_TIMESTAMP WHERE volunteer_id=? AND activity_id=? AND stage=0
                """, volunteer, id);
            case "checkpoint" -> db.update("""
                UPDATE attendance SET stage=2,checkpoint_at=CURRENT_TIMESTAMP,checkpoint_note=?
                WHERE volunteer_id=? AND activity_id=? AND stage=1
                """, required(input == null ? null : input.note(), "打卡说明", 500), volunteer, id);
            case "checkout" -> db.update("""
                UPDATE attendance SET stage=3,checkout_at=CURRENT_TIMESTAMP WHERE volunteer_id=? AND activity_id=? AND stage=2
                """, volunteer, id);
            default -> throw error(HttpStatus.NOT_FOUND, "操作不存在");
        };
        if (changed == 0) conflict("报名不存在，或当前进度不允许此操作");
        if (action.equals("checkout")) db.update("UPDATE volunteers SET points=points+10 WHERE id=?", volunteer);
    }

    @PostMapping("/posts")
    @ResponseStatus(HttpStatus.CREATED)
    public void post(@RequestBody Post input) {
        approved(input.volunteer());
        db.update("INSERT INTO posts (volunteer_id,title,content) VALUES (?,?,?)", input.volunteer(),
            required(input.title(), "帖子标题", 120), required(input.content(), "正文", 2000));
    }

    @GetMapping("/interactions/{kind}/{id}/comments")
    public List<Map<String, Object>> comments(@PathVariable String kind, @PathVariable long id) {
        exists(targetTable(kind), id);
        return db.queryForList("""
            SELECT c.*, v.nickname FROM comments c JOIN volunteers v ON c.volunteer_id=v.id
            WHERE c.kind=? AND c.target_id=? ORDER BY c.id
            """, kind, id);
    }

    @PostMapping("/interactions/{kind}/{id}/comments")
    @ResponseStatus(HttpStatus.CREATED)
    public void comment(@PathVariable String kind, @PathVariable long id, @RequestBody Comment input) {
        approved(input.volunteer());
        exists(targetTable(kind), id);
        db.update("INSERT INTO comments (volunteer_id,kind,target_id,content) VALUES (?,?,?,?)",
            input.volunteer(), kind, id, required(input.content(), "评论", 500));
    }

    @PutMapping("/interactions/{kind}/{id}/favorite")
    public void favorite(@PathVariable String kind, @PathVariable long id, @RequestParam long volunteer, @RequestParam boolean saved) {
        approved(volunteer);
        exists(targetTable(kind), id);
        if (saved) {
            try {
                db.update("INSERT INTO favorites (volunteer_id,kind,target_id) VALUES (?,?,?)", volunteer, kind, id);
            } catch (org.springframework.dao.DuplicateKeyException ignored) {
                // An existing favorite already satisfies the requested state.
            }
        } else {
            db.update("DELETE FROM favorites WHERE volunteer_id=? AND kind=? AND target_id=?", volunteer, kind, id);
        }
    }

    @PostMapping("/goods")
    @ResponseStatus(HttpStatus.CREATED)
    public void addGood(@RequestBody Good input) {
        if (input.cost() <= 0 || input.stock() < 0) throw error(HttpStatus.BAD_REQUEST, "积分须大于零，库存不能为负");
        db.update("INSERT INTO goods (title,cost,stock) VALUES (?,?,?)", required(input.title(), "商品名称", 120), input.cost(), input.stock());
    }

    @PostMapping("/goods/{id}/redeem")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public void redeem(@PathVariable long id, @RequestParam long volunteer) {
        approved(volunteer);
        var rows = db.queryForList("SELECT cost FROM goods WHERE id=? FOR UPDATE", id);
        if (rows.isEmpty()) throw error(HttpStatus.NOT_FOUND, "商品不存在");
        int cost = ((Number) rows.get(0).get("cost")).intValue();
        if (db.update("UPDATE goods SET stock=stock-1 WHERE id=? AND stock>0", id) == 0) conflict("商品已兑完");
        if (db.update("UPDATE volunteers SET points=points-? WHERE id=? AND points>=?", cost, volunteer, cost) == 0) {
            conflict("积分不足");
        }
        db.update("INSERT INTO redemptions (volunteer_id,good_id,cost) VALUES (?,?,?)", volunteer, id, cost);
    }

    private String targetTable(String kind) {
        return switch (kind) {
            case "activities", "posts" -> kind;
            default -> throw error(HttpStatus.NOT_FOUND, "互动对象不存在");
        };
    }

    private void approved(long id) {
        var rows = db.queryForList("SELECT status FROM volunteers WHERE id=?", id);
        if (rows.isEmpty() || !"APPROVED".equals(rows.get(0).get("status"))) {
            throw error(HttpStatus.FORBIDDEN, "请选择已通过认证的志愿者");
        }
    }

    private void exists(String table, long id) {
        if (db.queryForList("SELECT id FROM " + table + " WHERE id=?", id).isEmpty()) {
            throw error(HttpStatus.NOT_FOUND, "记录不存在");
        }
    }

    private String required(String value, String label, int max) {
        if (value == null || value.isBlank() || value.strip().length() > max) {
            throw error(HttpStatus.BAD_REQUEST, label + "长度应在 1 到 " + max + " 之间");
        }
        return value.strip();
    }

    private ResponseStatusException error(HttpStatus status, String reason) { return new ResponseStatusException(status, reason); }
    private void conflict(String reason) { throw error(HttpStatus.CONFLICT, reason); }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> knownError(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatusCode()).body(Map.of("error", failure.getReason()));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String, String> duplicate() { return Map.of("error", "该昵称或报名记录已存在，或关联记录无效"); }
}
