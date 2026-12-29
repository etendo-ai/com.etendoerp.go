FROM jsreport/jsreport:4.7.0

USER root
RUN apk add --no-cache chromium \
    && mkdir -p /app/data && chown -R jsreport:jsreport /app/data
ENV PUPPETEER_EXECUTABLE_PATH=/usr/bin/chromium-browser
USER jsreport
WORKDIR /app
COPY --chown=jsreport:jsreport --chmod=0644 jsreport.config.json jsreport-start.js ./

EXPOSE 5488
HEALTHCHECK --interval=15s --timeout=3s --start-period=10s --retries=5 CMD ["node", "/app/jsreport-start.js", "--healthcheck"]
CMD ["node", "/app/jsreport-start.js"]
