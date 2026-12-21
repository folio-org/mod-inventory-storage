-- Redefine the function of trg_update_holdings_record_statistical_code (see create-populate-triggers.sql):
-- statisticalCodeIds that is not an array (e.g. JSON null) and duplicate codes are skipped instead of failing
-- the UPDATE. A code that does not exist in statistical_code still fails on the foreign key.
-- holdingsStatisticalCodes removes invalid codes from holdings jsonb, but it does not change JSON null or other
-- non-array values, so without this any later update of such a holdings record would fail.
CREATE OR REPLACE FUNCTION ${myuniversity}_${mymodule}.update_holdings_record_statistical_code()
    RETURNS trigger AS
$$
BEGIN
    -- Delete existing entries for the holdings_record
    IF (TG_OP = 'UPDATE') THEN
        DELETE
        FROM ${myuniversity}_${mymodule}.holdings_record_statistical_code
        WHERE holdings_record_id = NEW.id;
    END IF;

    -- Insert new entries for the holdings_record
    IF jsonb_typeof(NEW.jsonb->'statisticalCodeIds') = 'array' THEN
        INSERT INTO ${myuniversity}_${mymodule}.holdings_record_statistical_code (holdings_record_id, statistical_code_id)
        SELECT NEW.id, jsonb_array_elements_text(NEW.jsonb->'statisticalCodeIds')::uuid
        ON CONFLICT DO NOTHING;
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
