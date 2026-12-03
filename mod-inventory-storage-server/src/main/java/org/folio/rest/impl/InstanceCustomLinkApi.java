package org.folio.rest.impl;

import static io.vertx.core.Future.succeededFuture;
import static org.folio.rest.support.ResponseHandlerUtil.handleFailure;

import io.vertx.core.AsyncResult;
import io.vertx.core.Context;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.ws.rs.core.Response;
import org.apache.commons.lang3.StringUtils;
import org.folio.rest.annotations.Validate;
import org.folio.rest.jaxrs.model.Error;
import org.folio.rest.jaxrs.model.Errors;
import org.folio.rest.jaxrs.model.InstanceCustomLink;
import org.folio.rest.jaxrs.model.InstanceCustomLinks;
import org.folio.rest.jaxrs.model.Parameter;
import org.folio.services.instance.InstanceCustomLinkService;
import org.folio.spring.SpringContextUtil;
import org.springframework.beans.factory.annotation.Autowired;
import org.z3950.zing.cql.CQLParseException;
import org.z3950.zing.cql.CQLParser;
import org.z3950.zing.cql.CQLSortNode;

@SuppressWarnings("java:S6813")
public class InstanceCustomLinkApi extends BaseApi<InstanceCustomLink, InstanceCustomLinks>
  implements org.folio.rest.jaxrs.resource.InstanceCustomLinks {

  public static final String INSTANCE_CUSTOM_LINK_TYPE_TABLE = "instance_custom_link";

  private static final String DEFAULT_SORT = " sortBy name";
  private static final String DEFAULT_QUERY = "cql.allRecords=1" + DEFAULT_SORT;
  private static final String FIELD_NAME = "name";
  private static final String FIELD_LINK_TEXT = "linkText";
  private static final String FIELD_LINK = "link";
  private static final List<String> QUERY_TOKENS = List.of("{{UUID}}", "{{HRID}}", "{{indexTitle}}");

  @Autowired
  private InstanceCustomLinkService service;

  public InstanceCustomLinkApi() {
    SpringContextUtil.autowireDependencies(this, Vertx.currentContext());
  }

  @Validate
  @Override
  public void getInstanceCustomLinks(String query, String totalRecords, int offset, int limit,
                                     Map<String, String> headers, Handler<AsyncResult<Response>> asyncResultHandler,
                                     Context vertxContext) {
    getEntities(withDefaultSort(query), totalRecords, offset, limit, headers, asyncResultHandler);
  }

  static String withDefaultSort(String query) {
    if (StringUtils.isBlank(query)) {
      return DEFAULT_QUERY;
    }
    try {
      if (new CQLParser().parse(query) instanceof CQLSortNode) {
        return query;
      }
    } catch (CQLParseException | IOException e) {
      return query;
    }
    return query + DEFAULT_SORT;
  }

  @Validate
  @Override
  public void postInstanceCustomLinks(InstanceCustomLink entity, Map<String, String> headers,
                                      Handler<AsyncResult<Response>> asyncResultHandler, Context vertxContext) {
    var errors = validate(entity);
    if (!errors.isEmpty()) {
      asyncResultHandler.handle(succeededFuture(
        PostInstanceCustomLinksResponse.respond422WithApplicationJson(new Errors().withErrors(errors))));
      return;
    }

    service.create(entity, headers)
      .onSuccess(id -> asyncResultHandler.handle(succeededFuture(PostInstanceCustomLinksResponse
        .respond201WithApplicationJson(entity.withId(id), PostInstanceCustomLinksResponse.headersFor201()))))
      .onFailure(handleFailure(asyncResultHandler));
  }

  @Validate
  @Override
  public void putInstanceCustomLinksById(String id, InstanceCustomLink entity, Map<String, String> headers,
                                         Handler<AsyncResult<Response>> asyncResultHandler, Context vertxContext) {
    var errors = validate(entity);
    if (!errors.isEmpty()) {
      asyncResultHandler.handle(succeededFuture(
        PutInstanceCustomLinksByIdResponse.respond422WithApplicationJson(new Errors().withErrors(errors))));
      return;
    }

    service.modify(id, entity, headers)
      .onSuccess(x -> asyncResultHandler.handle(succeededFuture(PutInstanceCustomLinksByIdResponse.respond204())))
      .onFailure(handleFailure(asyncResultHandler));
  }

  @Validate
  @Override
  public void getInstanceCustomLinksById(String id, Map<String, String> headers,
                                         Handler<AsyncResult<Response>> asyncResultHandler, Context vertxContext) {
    getEntityById(id, headers, asyncResultHandler);
  }

  @Validate
  @Override
  public void deleteInstanceCustomLinksById(String id, Map<String, String> headers,
                                            Handler<AsyncResult<Response>> asyncResultHandler, Context vertxContext) {
    deleteEntityById(id, headers, asyncResultHandler);
  }

  @Override
  protected String getReferenceTable() {
    return INSTANCE_CUSTOM_LINK_TYPE_TABLE;
  }

  @Override
  protected Class<InstanceCustomLink> getEntityClass() {
    return InstanceCustomLink.class;
  }

  @Override
  protected Class<InstanceCustomLinks> getEntityCollectionClass() {
    return InstanceCustomLinks.class;
  }

  private List<Error> validate(InstanceCustomLink entity) {
    List<Error> errors = new ArrayList<>();

    errors.addAll(validateName(entity));
    errors.addAll(validateLinkText(entity));
    errors.addAll(validateLink(entity));

    return errors;
  }

  private List<Error> validateName(InstanceCustomLink entity) {
    List<Error> errors = new ArrayList<>();

    if (entity.getName() != null) {
      var name = entity.getName();

      if (StringUtils.isBlank(name)) {
        errors.add(fieldError("blankString", FIELD_NAME, "cannot be a blank string", name));
      }
    }

    return errors;
  }

  private List<Error> validateLinkText(InstanceCustomLink entity) {
    List<Error> errors = new ArrayList<>();

    if (entity.getLinkText() != null) {
      var linkText = entity.getLinkText();

      if (StringUtils.isBlank(linkText)) {
        errors.add(fieldError("blankString", FIELD_LINK_TEXT, "cannot be a blank string", linkText));
      }
    }

    return errors;
  }

  private List<Error> validateLink(InstanceCustomLink entity) {
    List<Error> errors = new ArrayList<>();

    if (entity.getLink() != null) {
      var link = entity.getLink();

      // Check if any matches to tokens and any unrecognized tokens
      if (QUERY_TOKENS.stream().noneMatch(link::contains) && link.contains("{{") && link.contains("}}")) {
        errors.add(fieldError("missingToken", FIELD_LINK,
          "when tokens present, must be one of: " + QUERY_TOKENS, link));
      }

      // To check for URL validity, substitute known tokens with a valid URI character
      var substituted = QUERY_TOKENS.stream().reduce(link, (intermediate, token) -> intermediate.replace(token, "a"));
      try {
        var linkUri = new URI(substituted);
        linkUri.toURL();
        var linkScheme = linkUri.getScheme();
        if (!"http".equalsIgnoreCase(linkScheme) && !"https".equalsIgnoreCase(linkScheme)) {
          errors.add(fieldError("invalidScheme", FIELD_LINK, "does not start with http or https", link));
        }
      } catch (URISyntaxException | MalformedURLException | IllegalArgumentException e) {
        errors.add(fieldError("invalidUrl", FIELD_LINK, "not a valid URL", link));
      }
    }

    return errors;
  }

  private Error fieldError(String code, String field, String message, String value) {
    return new Error()
      .withCode(code)
      .withMessage(message)
      .withParameters(List.of(
        new Parameter().withKey(field).withValue(value)
      ));
  }
}
