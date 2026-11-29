function replayDownloads() {
  return {
    wrapComponents: {
      execute: (Execute, { React, fn }) => (props) => {
        const { method, path, specActions, specSelectors } = props;
        if (method !== "get" || !["/v1/maps/{map}/replay", "/v1/records/{id}/replay"].includes(path)) {
          return React.createElement(Execute, props);
        }

        function openDownload() {
          const operation = [path, method];
          specActions.validateParams(operation);
          if (!specSelectors.validateBeforeExecute(operation)) return;

          const spec = specSelectors.specJsonWithResolvedSubtrees().toJS();
          const { url } = fn.buildRequest({
            spec,
            operationId: spec.paths[path][method].operationId,
            parameters: specSelectors.parameterValues(operation).toJS(),
            contextUrl: new URL("/v1/openapi.json", window.location.href).href,
          });
          window.open(url, "_blank", "noopener,noreferrer");
        }

        return React.createElement("button", {
          type: "button",
          className: "btn execute opblock-control__btn",
          disabled: props.disabled,
          onClick: openDownload,
        }, "Open download");
      },
    },
  };
}

SwaggerUIBundle({
  dom_id: "#swagger-ui",
  url: "/v1/openapi.json",
  validatorUrl: null,
  queryConfigEnabled: false,
  supportedSubmitMethods: ["get", "head", "options"],
  plugins: [replayDownloads],
  requestInterceptor(request) {
    request.credentials = "omit";
    return request;
  },
});
