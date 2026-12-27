package dev.relay.controller;

import dev.relay.model.Entry;
import dev.relay.model.Experiment;
import dev.relay.model.Prompt;
import dev.relay.model.Rating;
import dev.relay.service.AccessService;
import dev.relay.service.ConsoleService;
import dev.relay.service.PromptService;
import dev.relay.service.RatingService;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/console")
class ConsoleController {
  private final ConsoleService console;
  private final PromptService prompts;
  private final RatingService ratings;

  ConsoleController(ConsoleService console, PromptService prompts, RatingService ratings) {
    this.console = console;
    this.prompts = prompts;
    this.ratings = ratings;
  }

  @GetMapping("/config")
  Object config(@RequestAttribute AccessService.Identity identity) {
    return console.config(identity);
  }

  record Draft(String name, String body) {}

  @PostMapping("/prompts")
  Prompt create(@RequestBody Draft p) {
    return prompts.create(p.name(), p.body());
  }

  @PostMapping("/experiments")
  void saveExperiment(@RequestBody Experiment e) {
    prompts.saveExperiment(e);
  }

  @PostMapping("/threshold")
  void threshold(@RequestBody Map<String, Double> body) {
    console.threshold(body.getOrDefault("value", 0d));
  }

  @PostMapping("/rate")
  void rate(@RequestBody Rating r) {
    ratings.rate(r, "");
  }

  @GetMapping("/rating")
  int rating(@RequestParam String id) {
    return ratings.rating(id);
  }

  @GetMapping("/logs")
  List<Entry> logs(
      @RequestParam(defaultValue = "24") int hours,
      @RequestParam(defaultValue = "") String team,
      @RequestParam(defaultValue = "") String model,
      @RequestParam(defaultValue = "") String filter,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "") Long before) {
    return console.logs(hours, team, model, filter, page, before);
  }

  @GetMapping("/stats")
  Object stats(
      @RequestParam(defaultValue = "24") int hours, @RequestParam(defaultValue = "") String team) {
    return console.stats(hours, team);
  }
}
