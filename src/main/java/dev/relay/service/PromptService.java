package dev.relay.service;

import dev.relay.model.Experiment;
import dev.relay.model.Failure;
import dev.relay.model.Prompt;
import dev.relay.repository.PromptRepository;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

@Service
public class PromptService {
  private final PromptRepository prompts;

  public PromptService(PromptRepository prompts) {
    this.prompts = prompts;
  }

  public List<Prompt> prompts() {
    return prompts.prompts();
  }

  public List<Experiment> experiments() {
    return prompts.experiments();
  }

  public synchronized Prompt create(String name, String text) {
    if (name == null
        || !name.matches("[a-zA-Z0-9_-]{1,48}")
        || text == null
        || text.isBlank()
        || text.length() > 8000)
      throw new Failure(400, "Use a short prompt name and 1–8000 characters of text");
    int version =
        prompts().stream()
                .filter(p -> p.name().equals(name))
                .mapToInt(Prompt::version)
                .max()
                .orElse(0)
            + 1;
    Prompt p = new Prompt(name, version, Privacy.scrub(text), System.currentTimeMillis());

    try {
      prompts.insert(p);
    } catch (DuplicateKeyException ex) {
      throw new Failure(409, "Version conflict. Retry save");
    }
    return p;
  }

  public void saveExperiment(Experiment e) {
    if (e.control() < 1 || e.variant() < 1) throw new Failure(400, "Choose two versions");
    if (e.percent() < 0 || e.percent() > 100 || e.control() == e.variant())
      throw new Failure(400, "Invalid split or identical versions");
    resolve(e.name(), e.control(), "");
    resolve(e.name(), e.variant(), "");

    prompts.saveExperiment(e);
  }

  public Prompt resolve(String name, int version, String key) {
    if (name == null || name.isBlank() || version < 0) throw new Failure(400, "Invalid prompt");
    var experiment = experiments().stream().filter(e -> e.name().equals(name)).findFirst();
    int target = version;
    if (target == 0 && experiment.isPresent()) {
      var e = experiment.get();
      target =
          Math.floorMod(Objects.hash(name, key), 100) < e.percent() ? e.variant() : e.control();
    }
    int v = target;
    return prompts().stream()
        .filter(p -> p.name().equals(name) && (v == 0 || p.version() == v))
        .max(Comparator.comparingInt(Prompt::version))
        .orElseThrow(() -> new Failure(404, "Prompt version not found"));
  }
}
