package dev.relay.service;

import dev.relay.model.Failure;
import dev.relay.model.Rating;
import dev.relay.repository.RequestRepository;
import org.springframework.stereotype.Service;

@Service
public class RatingService {
  private final RequestRepository requests;

  RatingService(RequestRepository requests) {
    this.requests = requests;
  }

  public void rate(Rating rating, String team) {
    if (rating.value() != 1 && rating.value() != -1) throw new Failure(400, "Invalid rating");
    if (!requests.rate(rating, team))
      throw new Failure(404, "Request not found or pending ingestion");
  }

  public int rating(String id) {
    Integer value = requests.rating(id);
    return value == null ? 0 : value;
  }
}
