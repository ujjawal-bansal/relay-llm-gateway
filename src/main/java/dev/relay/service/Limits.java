package dev.relay.service;

import dev.relay.model.Failure;
import dev.relay.model.Team;
import dev.relay.repository.LimitRepository;
import java.time.*;
import org.springframework.stereotype.Service;

@Service
public class Limits {
  private final LimitRepository ledger;

  public Limits(LimitRepository ledger) {
    this.ledger = ledger;
  }

  public record Hold(String key, long amount) {}

  private String key(Team team) {
    return "relay:usage:" + YearMonth.now(ZoneOffset.UTC) + ":" + team.name();
  }

  private long cap(Team team) {
    return Math.round(team.budget() * 1e9);
  }

  public long spent(Team team) {
    return ledger.spent(key(team));
  }

  void seed(Team team, long cost) {
    ledger.increment(key(team), cost);
  }

  public void check(Team team) {
    if (!ledger.take(team)) throw new Failure(429, "Rate limit exceeded");
  }

  public Hold admit(Team team, long amount) {
    String key = key(team);
    long result = ledger.admit(team, key, amount, cap(team));
    if (result == 0) throw new Failure(429, "Rate limit exceeded");
    if (result < 0) throw new Failure(402, "Monthly budget exceeded");
    return new Hold(key, amount);
  }

  public Hold reserve(Team team, long amount) {
    String key = key(team);
    if (!ledger.reserve(key, amount, cap(team))) throw new Failure(402, "Monthly budget exceeded");
    return new Hold(key, amount);
  }

  // Charge the original month even if the stream crosses midnight.
  public void settle(Hold hold, long charge) {
    long delta = charge - hold.amount();
    if (delta != 0) ledger.increment(hold.key(), delta);
  }
}
