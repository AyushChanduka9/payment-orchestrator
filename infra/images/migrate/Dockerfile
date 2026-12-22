# The migrations as an image, for the cloud. Build context is the repository root.
# db/seed, with the published development key, is deliberately not in here.
FROM flyway/flyway:11
COPY db/migrations /flyway/sql
COPY db/cloud /flyway/sql/cloud
ENV FLYWAY_LOCATIONS=filesystem:/flyway/sql
CMD ["migrate"]
