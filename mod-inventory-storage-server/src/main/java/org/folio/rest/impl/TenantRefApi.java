package org.folio.rest.impl;

import static org.folio.rest.tools.utils.TenantTool.tenantId;

import io.vertx.core.AsyncResult;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import javax.ws.rs.core.Response;
import org.apache.commons.io.IOUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.folio.InventoryKafkaTopic;
import org.folio.dbschema.Versioned;
import org.folio.kafka.services.KafkaAdminClientService;
import org.folio.rest.annotations.Validate;
import org.folio.rest.jaxrs.model.TenantAttributes;
import org.folio.rest.tools.utils.TenantLoading;
import org.folio.services.migration.BaseMigrationService;
import org.folio.services.migration.async.AsyncMigrationJobService;
import org.folio.services.migration.item.ItemShelvingOrderMigrationService;
import org.folio.utils.SampleDataIdRandomizer;

public class TenantRefApi extends TenantAPI {

  static final String AUTO_START_MIGRATIONS_BELOW_VERSION = "30.0.0";
  private static final String SAMPLE_LEAD = "sample-data";
  private static final String SAMPLE_KEY = "loadSample";
  private static final String REFERENCE_KEY = "loadReference";
  private static final String REFERENCE_LEAD = "ref-data";
  private static final String INSTANCES = "instance-storage/instances";
  private static final String HOLDINGS = "holdings-storage/holdings";
  private static final String ITEMS = "item-storage/items";
  private static final String INSTANCE_RELATIONSHIPS = "instance-storage/instance-relationships";
  private static final String BOUND_WITH_PARTS = "inventory-storage/bound-with-parts";
  private static final String SERVICE_POINTS_USERS = "service-points-users";

  private static final Logger log = LogManager.getLogger();
  final String[] refPaths = new String[] {
    "material-types",
    "loan-types",
    "identifier-types",
    "contributor-types",
    "service-points",
    "instance-relationship-types",
    "contributor-name-types",
    "instance-types",
    "instance-formats",
    "nature-of-content-terms",
    "classification-types",
    "instance-statuses",
    "statistical-code-types", "statistical-codes",
    "modes-of-issuance",
    "alternative-title-types",
    "electronic-access-relationships",
    "ill-policies",
    "holdings-types",
    "instance-note-types",
    "holdings-note-types",
    "item-note-types",
    "item-damaged-statuses",
    "holdings-sources",
    "bound-with/instances",
    "bound-with/holdingsrecords",
    "bound-with/items",
    "bound-with/bound-with-parts"
  };

  /**
   * Returns attributes.getModuleFrom() < featureVersion or attributes.getModuleFrom() is null.
   */
  static boolean isNew(TenantAttributes attributes, String featureVersion) {
    if (attributes.getModuleFrom() == null) {
      return true;
    }
    var since = new Versioned() {
    };
    since.setFromModuleVersion(featureVersion);
    return since.isNewForThisInstall(attributes.getModuleFrom());
  }

  @Validate
  @Override
  public void postTenant(TenantAttributes tenantAttributes, Map<String, String> headers,
                         Handler<AsyncResult<Response>> handler, Context context) {
    // delete Kafka topics if tenant purged
    var result = tenantAttributes.getPurge() != null && tenantAttributes.getPurge()
                          ? new KafkaAdminClientService(context.owner()).deleteKafkaTopics(InventoryKafkaTopic.values(),
      tenantId(headers))
                          : Future.succeededFuture();
    result.onComplete(x -> super.postTenant(tenantAttributes, headers, handler, context));
  }

  @Validate
  @Override
  Future<Integer> loadData(TenantAttributes attributes, String tenantId,
                           Map<String, String> headers, Context vertxContext) {

    // create topics before loading data
    var future = new KafkaAdminClientService(vertxContext.owner())
      .createKafkaTopics(InventoryKafkaTopic.values(), tenantId)
      .compose(x -> super.loadData(attributes, tenantId, headers, vertxContext));

    if (isNew(attributes, "20.0.0")) {
      future = loadDataForVersion20(attributes, headers, vertxContext, future);
    }

    if (isNew(attributes, "25.1.0")) {
      future = loadDataForVersion25(attributes, headers, vertxContext, future);
    }

    return future.compose(result -> runJavaMigrations(attributes, vertxContext, headers)
        .map(result))
      .onSuccess(result -> startBackgroundMigrations(attributes, vertxContext, headers));
  }

  /**
   * Starts the async migrations needed after the upgrade from Sunflower (a version below 30.0.0).
   * A new install and later upgrades do not start them; they can be started with
   * POST /inventory-storage/migrations/jobs. Errors are only logged.
   */
  private void startBackgroundMigrations(TenantAttributes attributes, Context vertxContext,
                                         Map<String, String> headers) {
    if (!shouldAutoStartMigrations(attributes)) {
      var moduleFrom = attributes.getModuleFrom();
      var moduleTo = attributes.getModuleTo();
      log.info("startBackgroundMigrations:: Async migrations are not started automatically, it is done only for"
          + " the upgrade from a version below {} [moduleFrom={}, moduleTo={}]", AUTO_START_MIGRATIONS_BELOW_VERSION,
        moduleFrom, moduleTo);
      return;
    }
    try {
      new AsyncMigrationJobService(vertxContext, headers).autoStartMigrations();
    } catch (Exception e) {
      log.error("Unable to auto-start async migrations", e);
    }
  }

  /**
   * Returns true for the upgrade from a version below 30.0.0 (Sunflower), false for a new install
   * and for later upgrades.
   */
  static boolean shouldAutoStartMigrations(TenantAttributes attributes) {
    return attributes.getModuleFrom() != null && isNew(attributes, AUTO_START_MIGRATIONS_BELOW_VERSION);
  }

  private Future<Integer> loadDataForVersion20(TenantAttributes attributes, Map<String, String> headers,
                                                Context vertxContext, Future<Integer> future) {
    var servicePoints = loadServicePoints();
    if (servicePoints.isEmpty()) {
      return Future.failedFuture(new IOException("Failed to load service points"));
    }

    var tl = new TenantLoading();
    configureReferenceData(tl);
    configureSampleData(tl, servicePoints);
    
    return future.compose(n -> tl.perform(attributes, headers, vertxContext, n));
  }

  private void configureReferenceData(TenantLoading tl) {
    tl.withKey(REFERENCE_KEY).withLead(REFERENCE_LEAD);
    tl.withIdContent();
    for (String p : refPaths) {
      tl.add(p);
    }
    tl.withPostIgnore();  // System call number type couldn't be updated
    tl.add("call-number-types");
  }

  private void configureSampleData(TenantLoading tl, List<JsonObject> servicePoints) {
    tl.withKey(SAMPLE_KEY).withLead(SAMPLE_LEAD);
    tl.withIdContent();
    tl.add("location-units/institutions");
    tl.add("location-units/campuses");
    tl.add("location-units/libraries");
    tl.add("locations");
    tl.add("holdings-sources");

    var idRandomizer = new SampleDataIdRandomizer();

    // Randomize instance IDs and HRIDs
    tl.withFilter(json -> randomizeInstance(idRandomizer, json));
    tl.add("instances", INSTANCES);
    tl.add("bound-with/instances", INSTANCES);

    // Update instanceId references in related entities
    tl.withFilter(idRandomizer::updateInstanceIdReferences);
    tl.add("holdingsrecords", HOLDINGS);
    tl.add("items", ITEMS);
    tl.add("bound-with/holdingsrecords", HOLDINGS);
    tl.add("bound-with/items", ITEMS);
    tl.add("bound-with/bound-with-parts", BOUND_WITH_PARTS);
    tl.withPostIgnore();
    tl.add("instance-relationships", INSTANCE_RELATIONSHIPS);

    tl.withFilter(service -> servicePointUserFilter(service, servicePoints))
      .withPostOnly()
      .withAcceptStatus(422)
      .add("users", SERVICE_POINTS_USERS);
  }

  private List<JsonObject> loadServicePoints() {
    var servicePoints = new LinkedList<JsonObject>();
    try {
      var urls = TenantLoading.getURLsFromClassPathDir(
        REFERENCE_LEAD + "/service-points");
      for (var url : urls) {
        var stream = url.openStream();
        var content = IOUtils.toString(stream, StandardCharsets.UTF_8);
        stream.close();
        servicePoints.add(new JsonObject(content));
      }
      return servicePoints;
    } catch (URISyntaxException | IOException ex) {
      return Collections.emptyList();
    }
  }

  private Future<Integer> loadDataForVersion25(TenantAttributes attributes, Map<String, String> headers,
                                                Context vertxContext, Future<Integer> future) {
    var idRandomizer = new SampleDataIdRandomizer();

    var tl = new TenantLoading();
    tl.withKey(SAMPLE_KEY).withLead(SAMPLE_LEAD);
    tl.withIdContent();

    // Randomize instance IDs and HRIDs for version 25.1 instances
    tl.withFilter(json -> randomizeInstance(idRandomizer, json));
    tl.add("bound-with/instances-25.1", INSTANCES);

    // Update references in version 25.1 related entities
    tl.withFilter(idRandomizer::updateInstanceIdReferences);
    tl.add("bound-with/holdingsrecords-25.1", HOLDINGS);
    tl.add("bound-with/items-25.1", ITEMS);
    tl.add("bound-with/bound-with-parts-25.1", BOUND_WITH_PARTS);

    return future.compose(n -> tl.perform(attributes, headers, vertxContext, n));
  }

  private Future<Void> runJavaMigrations(TenantAttributes ta, Context context,
                                         Map<String, String> okapiHeaders) {

    log.info("About to start java migrations...");

    var javaMigrations = List.of(
      new ItemShelvingOrderMigrationService(context, okapiHeaders));

    var startedMigrations = javaMigrations.stream()
      .filter(javaMigration -> javaMigration.shouldExecuteMigration(ta))
      .map(BaseMigrationService::runMigration)
      .toList();

    return Future.all(startedMigrations)
      .onSuccess(notUsed -> log.info("Java migrations has been completed"))
      .onFailure(error -> log.error("Some java migrations failed", error))
      .mapEmpty();
  }

  private String randomizeInstance(SampleDataIdRandomizer idRandomizer, String json) {
    var randomizedIdJson = idRandomizer.randomizeInstanceId(json);
    return idRandomizer.randomizeHrid(randomizedIdJson);
  }

  private String servicePointUserFilter(String service, List<JsonObject> servicePoints) {
    var jsonInput = new JsonObject(service);
    var jsonOutput = new JsonObject();
    jsonOutput.put("userId", jsonInput.getString("id"));
    var ar = new JsonArray();
    for (var pt : servicePoints) {
      ar.add(pt.getString("id"));
    }
    jsonOutput.put("servicePointsIds", ar);
    jsonOutput.put("defaultServicePointId", ar.getString(0));
    var res = jsonOutput.encodePrettily();
    log.info("servicePointUser result : {}", res);
    return res;
  }
}
