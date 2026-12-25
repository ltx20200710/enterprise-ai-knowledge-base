package com.ltx.rag.web;

import com.ltx.rag.common.BizException;
import com.ltx.rag.config.AuthInterceptor;
import com.ltx.rag.core.HybridRetriever;
import com.ltx.rag.domain.Models.KnowledgeBase;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.repo.RagRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 部门与知识库接口：知识库列表只返回用户有权访问的（本部门+公开，系统管理员全部）。 */
@RestController
@RequestMapping("/api")
public class OrgController {
    private final RagRepository repo;
    private final HybridRetriever retriever;

    public OrgController(RagRepository repo, HybridRetriever retriever) {
        this.repo = repo;
        this.retriever = retriever;
    }

    public record CreateKbReq(String name, Long departmentId, String description, String visibility) {}

    /**
     * 部门目录（公开接口）：只返回 id/名称/编码/描述，
     * 不返回成员数/文档数，避免未登录用户摸清组织规模与文档分布。
     */
    @GetMapping("/departments")
    public Api.Response<List<Map<String, Object>>> departments() {
        return Api.ok(repo.listDepartments().stream().map(d -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", d.id());
            m.put("name", d.name());
            m.put("code", d.code());
            m.put("description", d.description());
            return m;
        }).toList());
    }

    @GetMapping("/knowledge-bases")
    public Api.Response<List<Map<String, Object>>> knowledgeBases(HttpServletRequest req) {
        User user = AuthInterceptor.currentUser(req);
        Set<Long> allowed = retriever.accessibleKbIds(user);
        Map<Long, long[]> counts = repo.kbCounts(); // 聚合 SQL，消逐库 N+1
        return Api.ok(repo.listKnowledgeBases().stream()
                .filter(kb -> allowed.contains(kb.id()))
                .map(kb -> kbView(kb, counts)).toList());
    }

    @PostMapping("/knowledge-bases")
    public Api.Response<Map<String, Object>> createKnowledgeBase(HttpServletRequest req, @RequestBody CreateKbReq body) {
        User user = AuthInterceptor.currentUser(req);
        if (body.name() == null || body.name().isBlank()) throw BizException.badRequest("知识库名称不能为空");
        if (body.name().strip().length() > 128) throw BizException.badRequest("知识库名称过长（上限 128 字）");
        if (body.description() != null && body.description().length() > 512) {
            throw BizException.badRequest("知识库描述过长（上限 512 字）");
        }
        String visibility = body.visibility() == null ? "DEPARTMENT" : body.visibility().toUpperCase();
        if (!visibility.equals("DEPARTMENT") && !visibility.equals("PUBLIC")) {
            throw BizException.badRequest("visibility 只能为 DEPARTMENT 或 PUBLIC");
        }
        Long deptId = body.departmentId();
        if (visibility.equals("PUBLIC")) {
            if (!user.isSysAdmin()) throw BizException.forbidden("只有系统管理员可创建公司公开知识库");
            deptId = null;
        } else {
            if (deptId == null) deptId = user.departmentId();
            if (deptId == null || repo.findDepartment(deptId) == null) throw BizException.badRequest("请选择所属部门");
            if (!user.isSysAdmin() && !(user.isDeptAdmin() && deptId.equals(user.departmentId()))) {
                throw BizException.forbidden("只有本部门管理员或系统管理员可创建知识库");
            }
        }
        long id = repo.insertKb(body.name().strip(), deptId, body.description(), visibility);
        return Api.ok(kbView(repo.findKb(id), repo.kbCounts()));
    }

    private Map<String, Object> kbView(KnowledgeBase kb, Map<Long, long[]> counts) {
        long[] c = counts.getOrDefault(kb.id(), new long[]{0, 0});
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", kb.id());
        m.put("name", kb.name());
        m.put("departmentId", kb.departmentId());
        m.put("departmentName", kb.departmentName());
        m.put("description", kb.description());
        m.put("docCount", c[0]);
        m.put("chunkCount", c[1]);
        m.put("visibility", kb.visibility());
        return m;
    }
}
