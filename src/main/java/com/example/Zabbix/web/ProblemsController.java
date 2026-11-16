package com.example.Zabbix.web;

import com.example.Zabbix.service.ProblemsService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

@Controller
public class ProblemsController {

    private final ProblemsService problemsService;

    public ProblemsController(ProblemsService problemsService) {
        this.problemsService = problemsService;
    }

    @GetMapping("/problems")
    public String problems(@RequestParam(required = false) String hostId, Model model) {
        ProblemsService.ProblemsData data = problemsService.getProblems(hostId);
        model.addAttribute("problems", data.problems());
        model.addAttribute("demoMode", data.demo());
        model.addAttribute("errorMessage", data.errorMessage());
        model.addAttribute("hostId", hostId);
        model.addAttribute("filteredByHost", hostId != null && !hostId.isBlank());
        return "problems";
    }
}
