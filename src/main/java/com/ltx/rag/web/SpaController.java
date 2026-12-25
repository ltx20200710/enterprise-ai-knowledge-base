package com.ltx.rag.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** SPA history 路由回退：前端页面路径刷新时转发到 index.html，API 与 MCP 路径不受影响。 */
@Controller
public class SpaController {
    @GetMapping({"/login", "/knowledge", "/mcp", "/profile", "/admin", "/403", "/404"})
    public String forward() {
        return "forward:/index.html";
    }
}
