-- Redefine the function of trg_update_instance_statistical_code (see create-populate-triggers.sql):
-- statisticalCodeIds that is not an array (e.g. JSON null) and duplicate codes are skipped instead of failing
-- the UPDATE. A code that does not exist in statistical_code still fails on the foreign key.
-- The instance is also updated by holdings and item triggers (complete_updated_date), so a single such instance
-- would make updates of its holdings and items fail, including itemDataMigration.
CREATE OR REPLACE FUNCTION ${myuniversity}_${mymodule}.update_instance_statistical_code()
    RETURNS trigger AS
$$
BEGIN
    -- Delete existing entries for the instance
    IF (TG_OP = 'UPDATE') THEN
        DELETE
        FROM ${myuniversity}_${mymodule}.instance_statistical_code
        WHERE instance_id = OLD.id;
    END IF;

    -- Insert new entries for the instance
    IF jsonb_typeof(NEW.jsonb->'statisticalCodeIds') = 'array' THEN
        INSERT INTO ${myuniversity}_${mymodule}.instance_statistical_code (instance_id, statistical_code_id)
        SELECT NEW.id, jsonb_array_elements_text(NEW.jsonb->'statisticalCodeIds')::uuid
        ON CONFLICT DO NOTHING;
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
