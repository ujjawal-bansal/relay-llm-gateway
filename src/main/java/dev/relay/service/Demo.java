package dev.relay.service;

import dev.relay.config.Settings;
import dev.relay.model.Entry;
import dev.relay.model.Experiment;
import dev.relay.model.Message;
import dev.relay.model.Model;
import dev.relay.model.Query;
import dev.relay.model.Team;
import dev.relay.repository.RequestRepository;
import java.time.*;
import java.util.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class Demo {
  final Settings cfg;
  final List<Model> models;
  final PromptService prompts;
  final Ingestion ingestion;
  final Limits limits;
  final Random random = new Random(5719);
  final String[] examples = {
    "Summarize the latest release notes in three bullet points.",
    "Draft a helpful response to a customer asking for a refund.",
    "Explain how token buckets work in plain English.",
    "Suggest three names for a new analytics feature.",
    "Explain how an LLM gateway works."
  };
  final long start = System.currentTimeMillis();
  int serial;

  Demo(
      Settings cfg,
      PromptService prompts,
      RequestRepository requests,
      Ingestion ingestion,
      Limits limits) {
    this.cfg = cfg;
    this.prompts = prompts;
    this.ingestion = ingestion;
    this.limits = limits;
    models = cfg.models.stream().filter(cfg::enabled).toList();
    if (!cfg.demo) return;
    if (models.isEmpty()) throw new IllegalStateException("Enable at least one demo provider");
    prompts.create("support-reply", "Answer support questions in a warm, concise voice.");
    prompts.create("support-reply", "Start with a specific solution. Offer one next step.");
    prompts.saveExperiment(new Experiment("support-reply", 1, 2, 50));
    prompts.create("summarizer", "Summarize in three short bullets.");
    for (int i = 60 * 48; i > 0; i--) {
      double x = 48 - i % 48;
      double wave =
          1 + .25 * Math.sin(x * .34 - 1) + .13 * Math.sin(x * .84) + .13 * Math.sin(x * .17 + 1);
      int count =
          (int) ((i > 96 ? 28 : i > 48 ? 410 : 480) * wave * (.83 + random.nextDouble() * .34));
      for (int j = 0; j < count; j++) {
        long time = start - 1800000L * i + 1790000L * j / count;
        requests.save(sample(time, i > 48, -1));
      }
    }
    for (int i = models.size() - 1; i >= 0; i--)
      requests.save(sample(start - 2200L * (i + 1), false, i));
  }

  private Entry sample(long time, boolean old, int fixed) {
    int index = fixed >= 0 ? fixed : (int) (Math.pow(random.nextDouble(), 1.5) * models.size());
    Model model = models.get(index);
    Team team = cfg.teams.get(fixed >= 0 ? fixed % 4 : random.nextInt(4));
    int status = fixed < 0 && random.nextDouble() < .017 ? 429 : 200;
    boolean hit =
        status == 200 && (fixed >= 0 ? fixed == 2 : random.nextDouble() < (old ? .212 : .248));
    int in = random.nextInt(90, 1900), out = random.nextInt(24, 880);
    long cost = status == 200 ? model.cost(in, out) : 0;
    long ms = hit ? random.nextInt(18, 82) : random.nextInt(210, old ? 1640 : 1460);
    if (random.nextInt(55) == 0) ms += random.nextInt(900, 2600);
    int sample = random.nextInt(examples.length),
        version = sample == 1 ? random.nextInt(1, 3) : sample == 0 ? 1 : 0;
    String prompt = sample == 1 ? "support-reply" : sample == 0 ? "summarizer" : "";
    List<Message> messages = new ArrayList<>();
    if (version > 0)
      messages.add(new Message("system", prompts.resolve(prompt, version, "").body()));
    messages.add(new Message("user", examples[sample]));
    Query q = new Query(messages, 1024, 0, prompt, version);
    String id = "chatcmpl-sample-" + (++serial);
    if (time
        >= YearMonth.now(ZoneOffset.UTC)
            .atDay(1)
            .atStartOfDay(ZoneOffset.UTC)
            .toInstant()
            .toEpochMilli()) limits.seed(team, hit ? 0 : cost);
    return new Entry(
        id,
        time,
        team.name(),
        model.id(),
        model.id(),
        status,
        ms,
        in,
        out,
        hit ? 0 : cost,
        hit ? cost : 0,
        hit ? "hit" : "miss",
        hit ? .95 + random.nextDouble() * .05 : .76,
        0,
        q,
        status == 200
            ? "Sample response for the demo workspace. Replay this request to see the simulated"
                + " stream."
            : "",
        status != 200 ? "Rate limit exceeded" : "",
        true);
  }

  @Scheduled(fixedDelay = 7100, initialDelay = 7100)
  synchronized void emit() {
    if (cfg.demo) ingestion.record(sample(System.currentTimeMillis(), false, -1));
  }
}
