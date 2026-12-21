package dev.payorch.routing;

import dev.payorch.core.PaymentMethod;
import java.util.Set;

/** Static facts about a gateway: what it supports. Order in the list = priority. */
public record GatewayProfile(String name, Set<PaymentMethod> methods, Set<String> currencies) {}
