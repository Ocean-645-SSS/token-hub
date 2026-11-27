package com.tokenhub.mapper;
import com.tokenhub.entity.ModelRequest;
import org.apache.ibatis.annotations.*;
import java.time.LocalDateTime;
import java.util.List;
public interface ModelRequestMapper {
 @Insert("insert into model_request(request_id,user_id,api_key_id,model_code,reserved_tokens,status,reservation_active,streaming,request_fingerprint,stream_deadline_at) values(#{requestId},#{userId},#{apiKeyId},#{modelCode},#{reservedTokens},#{status},true,#{streaming},#{requestFingerprint},#{streamDeadlineAt})") @Options(useGeneratedKeys=true,keyProperty="id") int insert(ModelRequest request);
 @Select("select * from model_request where request_id=#{requestId}") ModelRequest findByRequestId(@Param("requestId") String requestId);
 @Select("select * from model_request where request_id=#{requestId} for update")
 ModelRequest lockByRequestId(@Param("requestId") String requestId);
 @Update("update model_request set provider_code=#{providerCode},retry_count=#{retryCount} where request_id=#{requestId} and status='PROCESSING'")
 int recordAttempt(ModelRequest request);
 @Update("""
     update model_request set provider_response_id=#{responseId}
     where request_id=#{requestId} and streaming=true and status in ('PROCESSING','BILLING_UNKNOWN')
       and provider_code is not null and provider_response_id is null
     """)
 int recordStreamResponseId(@Param("requestId") String requestId, @Param("responseId") String responseId);
 @Update("update model_request set reservation_active=false,provider_code=#{providerCode},input_tokens=#{inputTokens},output_tokens=#{outputTokens},total_tokens=#{totalTokens},retry_count=#{retryCount},provider_cost_status=#{providerCostStatus},result_reference=#{resultReference},status=#{status},finished_at=current_timestamp where request_id=#{requestId} and status='PROCESSING'") int finish(ModelRequest request);
 @Select("""
     select request_id from model_request
     where status='PROCESSING' and (
       (streaming=false and created_at < #{before})
       or (streaming=true and stream_deadline_at <= #{now})
     )
     """)
 List<ModelRequest> listExpired(@Param("before") LocalDateTime before, @Param("now") LocalDateTime now);

 @Update("""
     update model_request set input_tokens=#{inputTokens},output_tokens=#{outputTokens},
       total_tokens=#{totalTokens},provider_cost_status='KNOWN'
     where request_id=#{requestId} and streaming=true and status='PROCESSING'
       and provider_cost_status='UNKNOWN' and reservation_active=true and provider_code is not null
     """)
 int checkpointStreamUsage(ModelRequest request);

 @Update("""
     update model_request set input_tokens=#{inputTokens},output_tokens=#{outputTokens},total_tokens=#{totalTokens}
     where request_id=#{requestId} and streaming=true and status='BILLING_UNKNOWN'
       and provider_cost_status='UNKNOWN' and reservation_active=false and provider_code is not null
       and total_tokens is null
     """)
 int checkpointReleasedStreamUsage(ModelRequest request);

 @Select("""
     select request_id,input_tokens,output_tokens from model_request
     where streaming=true and status='BILLING_UNKNOWN' and provider_cost_status='UNKNOWN'
       and reservation_active=false and input_tokens is not null and output_tokens is not null and total_tokens is not null
     """)
 List<ModelRequest> listUnsettledStreamUsage();

 @Update("""
     update model_request set input_tokens=#{inputTokens},output_tokens=#{outputTokens},
       total_tokens=#{totalTokens},provider_cost_status='KNOWN'
     where request_id=#{requestId} and streaming=true and status='BILLING_UNKNOWN'
       and provider_cost_status='UNKNOWN' and reservation_active=false and provider_code is not null
       and (total_tokens is null or (input_tokens=#{inputTokens} and output_tokens=#{outputTokens} and total_tokens=#{totalTokens}))
     """)
 int reconcileStreamUsage(ModelRequest request);
}
