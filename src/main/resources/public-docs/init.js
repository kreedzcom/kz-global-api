SwaggerUIBundle({
  dom_id: "#swagger-ui",
  url: "/v1/openapi.json",
  validatorUrl: null,
  queryConfigEnabled: false,
  supportedSubmitMethods: ["get", "head", "options"],
  requestInterceptor(request) {
    request.credentials = "omit";
    return request;
  },
});
