#pragma once
#include <stdint.h>
#if (defined(__GNUC__) || defined(__clang__)) && !defined(__TINYC__)
#define GS_ALIGN1 __attribute__((aligned(1)))
#else
#define GS_ALIGN1
#endif
typedef int16_t gs_i16 GS_ALIGN1;
typedef int32_t gs_i32 GS_ALIGN1;
typedef int64_t gs_i64 GS_ALIGN1;
typedef uint16_t gs_u16 GS_ALIGN1;
typedef uint32_t gs_u32 GS_ALIGN1;
typedef uint64_t gs_u64 GS_ALIGN1;
typedef float gs_f32 GS_ALIGN1;
typedef double gs_f64 GS_ALIGN1;
typedef struct gs_stack gs_stack;
#pragma pack(push, 1)
typedef struct { uint8_t *base; int64_t len; } gs_rhdr;
typedef struct { gs_rhdr *hdr; gs_stack *stk; } gs_rref;
typedef struct { gs_rhdr *hdr; gs_stack *stk; gs_rhdr *fl; gs_stack *flstk; } gs_pref;

typedef struct { double e[23]; } a23_f64;

typedef struct { uint64_t e[20]; } a20_u64;

typedef struct { uint64_t e[28]; } a28_u64;

typedef struct { uint64_t e[1392]; } a1392_u64;

typedef struct vec2_g_f32 vec2_g_f32;
struct vec2_g_f32 {
    float x_g;
    float y_g;
};

typedef struct vec3_g_f32 vec3_g_f32;
struct vec3_g_f32 {
    float x_g;
    float y_g;
    float z_g;
};

typedef struct vec4_g_f32 vec4_g_f32;
struct vec4_g_f32 {
    float x_g;
    float y_g;
    float z_g;
    float w_g;
};

typedef struct vec2_g_f64 vec2_g_f64;
struct vec2_g_f64 {
    double x_g;
    double y_g;
};

typedef struct vec3_g_f64 vec3_g_f64;
struct vec3_g_f64 {
    double x_g;
    double y_g;
    double z_g;
};

typedef struct vec4_g_f64 vec4_g_f64;
struct vec4_g_f64 {
    double x_g;
    double y_g;
    double z_g;
    double w_g;
};

typedef struct vec2_g_i32 vec2_g_i32;
struct vec2_g_i32 {
    int32_t x_g;
    int32_t y_g;
};

typedef struct vec3_g_i32 vec3_g_i32;
struct vec3_g_i32 {
    int32_t x_g;
    int32_t y_g;
    int32_t z_g;
};

typedef struct vec4_g_i32 vec4_g_i32;
struct vec4_g_i32 {
    int32_t x_g;
    int32_t y_g;
    int32_t z_g;
    int32_t w_g;
};

typedef struct gfx_mat4_g3 gfx_mat4_g3;
struct gfx_mat4_g3 {
    vec4_g_f32 c0_g;
    vec4_g_f32 c1_g;
    vec4_g_f32 c2_g;
    vec4_g_f32 c3_g;
};

typedef struct { uint8_t e[8]; } a8_u8;

typedef struct { uint8_t *data; int64_t len; } sl_u8;

typedef struct { sl_u8 e[8]; } a8_sl_u8;

typedef struct { vec3_g_i32 e[16]; } a16_vec3_g_i32;

typedef struct Cell_g Cell_g;
struct Cell_g {
    int64_t x_g;
    int64_t y_g;
    int64_t z_g;
};

typedef struct { Cell_g e[6]; } a6_Cell_g;

typedef struct { vec2_g_f32 e[4]; } a4_vec2_g_f32;

typedef struct { uint8_t e[4]; } a4_u8;

typedef struct World_g World_g;
typedef World_g *r_World_g GS_ALIGN1;
typedef struct SaveHeader_g SaveHeader_g;
typedef SaveHeader_g *r_SaveHeader_g GS_ALIGN1;
typedef struct Player_g Player_g;
struct Player_g {
    vec3_g_f32 feet_g;
    float velocity_g;
    float yaw_g;
    float pitch_g;
    uint8_t grounded_g;
};

typedef struct Turtle_g Turtle_g;
struct Turtle_g {
    float home_x_g;
    float home_z_g;
    float rx_g;
    float rz_g;
    float angle_g;
    float speed_g;
    float phase_g;
    float x_g;
    float y_g;
    float z_g;
    float yaw_g;
    float roll_g;
    float pitch_g;
};

typedef struct Hit_g Hit_g;
struct Hit_g {
    uint8_t found_g;
    Cell_g at_g;
    Cell_g before_g;
    float distance_g;
};

typedef struct { gs_i32 *data; int64_t len; } sl_i32;

typedef struct Session_g Session_g;
typedef Session_g *r_Session_g GS_ALIGN1;
typedef struct Renderer_g Renderer_g;
typedef Renderer_g *r_Renderer_g GS_ALIGN1;
typedef struct gfx_Texture_g3 gfx_Texture_g3;
struct gfx_Texture_g3 {
    uint32_t id_g;
};

typedef struct FrameState_g FrameState_g;
typedef struct Pose_g Pose_g;
struct Pose_g {
    float x_g;
    float y_g;
    float z_g;
    float yaw_g;
    float pitch_g;
    float velocity_g;
};

typedef struct FrameFlags_g FrameFlags_g;
struct FrameFlags_g {
    uint8_t running_g;
    uint8_t grounded_g;
    uint8_t crafting_g;
    uint8_t paused_g;
    uint8_t help_g;
};

struct FrameState_g {
    int64_t frame_g;
    Pose_g pose_g;
    int32_t selected_g;
    int32_t tool_g;
    float progress_g;
    FrameFlags_g flags_g;
    uint8_t gs_pad0[7];
};

typedef struct Controls_g Controls_g;
struct Controls_g {
    float look_dx_g;
    float look_dy_g;
    float wheel_g;
    float pointer_x_g;
    float pointer_y_g;
    int32_t slot_g;
    uint8_t w_g;
    uint8_t a_g;
    uint8_t s_g;
    uint8_t d_g;
    uint8_t jump_g;
    uint8_t run_g;
    uint8_t sneak_g;
    uint8_t look_left_g;
    uint8_t look_right_g;
    uint8_t look_up_g;
    uint8_t look_down_g;
    uint8_t e_down_g;
    uint8_t e_pressed_g;
    uint8_t help_pressed_g;
    uint8_t pause_pressed_g;
    uint8_t craft_pressed_g;
    uint8_t save_pressed_g;
    uint8_t load_pressed_g;
    uint8_t screenshot_pressed_g;
    uint8_t pointer_active_g;
    uint8_t mouse_left_down_g;
    uint8_t mouse_left_pressed_g;
    uint8_t mouse_right_down_g;
    uint8_t mouse_right_pressed_g;
    uint8_t mouse_middle_down_g;
    uint8_t mouse_middle_pressed_g;
    uint8_t fly_pressed_g;
    uint8_t gs_pad0[1];
};

typedef struct { uint8_t e[7]; } a7_u8;

typedef Controls_g *r_Controls_g GS_ALIGN1;
typedef FrameState_g *r_FrameState_g GS_ALIGN1;
typedef gs_i64 *r_i64 GS_ALIGN1;
typedef struct { int32_t e[8]; } a8_i32;

struct SaveHeader_g {
    uint32_t version_g;
    uint32_t seed_g;
    Player_g player_g;
    a8_i32 bag_g;
    int32_t tool_g;
    int32_t selected_g;
};

typedef struct { uint8_t e[1638400]; } a1638400_u8;

typedef struct { vec4_g_f32 e[16]; } a16_vec4_g_f32;

typedef struct { uint8_t len; uint8_t e[100]; } l100_u8;

typedef struct Debris_g Debris_g;
struct Debris_g {
    vec3_g_f32 pos_g;
    vec3_g_f32 velocity_g;
    float life_g;
    int64_t tile_g;
};

typedef struct { Debris_g e[48]; } a48_Debris_g;

typedef struct { int64_t e[25600]; } a25600_i64;

typedef struct { uint8_t e[100]; } a100_b;

typedef struct { Turtle_g e[3]; } a3_Turtle_g;

struct World_g {
    SaveHeader_g game_g;
    a1638400_u8 blocks_g;
    float day_time_g;
    a16_vec4_g_f32 lamps_g;
    int64_t lamp_count_g;
    l100_u8 message_g;
    float message_time_g;
    a48_Debris_g debris_g;
    int64_t next_debris_g;
    a25600_i64 column_top_g;
    a100_b dirty_chunks_g;
    int64_t revision_g;
    uint8_t flying_g;
    a3_Turtle_g turtles_g;
};

typedef struct gfx_Sampler_g3 gfx_Sampler_g3;
struct gfx_Sampler_g3 {
    uint32_t id_g;
};

typedef struct gfx_Pipeline_g3 gfx_Pipeline_g3;
struct gfx_Pipeline_g3 {
    uint32_t id_g;
};

typedef struct gfx_Buffer_g3 gfx_Buffer_g3;
struct gfx_Buffer_g3 {
    uint32_t id_g;
};

typedef struct ChunkMesh_g ChunkMesh_g;
struct ChunkMesh_g {
    gfx_Buffer_g3 vertices_g;
    gfx_Buffer_g3 indices_g;
    int64_t count_g;
    gfx_Buffer_g3 water_vertices_g;
    gfx_Buffer_g3 water_indices_g;
    int64_t water_count_g;
};

typedef struct { ChunkMesh_g e[100]; } a100_ChunkMesh_g;

struct Renderer_g {
    gfx_Texture_g3 atlas_g;
    gfx_Sampler_g3 sampler_g;
    gfx_Pipeline_g3 world_pipeline_g;
    gfx_Pipeline_g3 water_pipeline_g;
    gfx_Pipeline_g3 sky_pipeline_g;
    gfx_Pipeline_g3 hud_pipeline_g;
    gfx_Buffer_g3 hud_buffer_g;
    gfx_Buffer_g3 debris_buffer_g;
    gfx_Buffer_g3 turtle_buffer_g;
    a100_ChunkMesh_g chunks_g;
};

typedef struct Play_g Play_g;
struct Play_g {
    uint8_t crafting_g;
    uint8_t paused_g;
    uint8_t help_g;
    int64_t drawn_g;
    float elapsed_g;
    float fps_g;
    float accumulator_g;
    float progress_g;
    Cell_g mining_at_g;
    float place_delay_g;
    uint8_t wait_for_buttons_g;
};

struct Session_g {
    World_g world_g;
    Renderer_g renderer_g;
    Play_g play_g;
    uint8_t opened_g;
    uint8_t running_g;
    int64_t frame_limit_g;
    uint8_t pause_on_blur_g;
};

typedef struct { int64_t e[13]; } a13_i64;

typedef struct { vec2_g_f32 e[8]; } a8_vec2_g_f32;

typedef struct { SaveHeader_g e[1]; } a1_SaveHeader_g;

typedef struct { uint8_t e[256000]; } a256000_u8;

typedef struct { float e[1]; } a1_f32;

typedef struct { int32_t e[3]; } a3_i32;

typedef struct { uint8_t e[1]; } a1_u8;

typedef struct { uint8_t e[5]; } a5_u8;

typedef struct { int32_t e[2]; } a2_i32;

typedef struct { int32_t e[6]; } a6_i32;

typedef struct { uint8_t e[2]; } a2_u8;

typedef struct { int64_t e[6]; } a6_i64;

typedef struct Vertex_g Vertex_g;
struct Vertex_g {
    vec3_g_f32 pos_g;
    vec3_g_f32 normal_g;
    vec2_g_f32 uv_g;
    float shade_g;
    float material_g;
};

typedef struct gfx_SamplerDesc_g3 gfx_SamplerDesc_g3;
struct gfx_SamplerDesc_g3 {
    int32_t min_filter_g;
    int32_t mag_filter_g;
    int32_t mip_filter_g;
    int32_t wrap_u_g;
    int32_t wrap_v_g;
    int32_t wrap_w_g;
    float max_anisotropy_g;
    int32_t compare_g;
};

typedef gfx_SamplerDesc_g3 *r_gfx_SamplerDesc_g3 GS_ALIGN1;
typedef struct gfx_PipelineDesc_g3 gfx_PipelineDesc_g3;
typedef struct { uint8_t e[16]; } a16_u8;

struct gfx_PipelineDesc_g3 {
    int32_t primitive_g;
    int32_t cull_g;
    uint8_t clockwise_g;
    uint8_t wireframe_g;
    uint8_t depth_test_g;
    uint8_t depth_write_g;
    int32_t depth_compare_g;
    int32_t blend_g;
    int32_t instance_location_g;
    float depth_bias_g;
    float depth_bias_slope_g;
    a16_u8 formats_g;
};

typedef gfx_PipelineDesc_g3 *r_gfx_PipelineDesc_g3 GS_ALIGN1;
typedef struct { Vertex_g e[288]; } a288_Vertex_g;

typedef struct { Vertex_g e[4096]; } a4096_Vertex_g;

typedef struct gfx_TextureDesc_g3 gfx_TextureDesc_g3;
struct gfx_TextureDesc_g3 {
    int32_t kind_g;
    int32_t format_g;
    int32_t usage_g;
    int32_t width_g;
    int32_t height_g;
    int32_t depth_g;
    int32_t mips_g;
    int32_t samples_g;
};

typedef gfx_TextureDesc_g3 *r_gfx_TextureDesc_g3 GS_ALIGN1;
typedef struct gfx_Region_g3 gfx_Region_g3;
struct gfx_Region_g3 {
    int32_t mip_g;
    int32_t layer_g;
    int32_t x_g;
    int32_t y_g;
    int32_t z_g;
    int32_t w_g;
    int32_t h_g;
    int32_t d_g;
};

typedef gfx_Region_g3 *r_gfx_Region_g3 GS_ALIGN1;
typedef struct { uint32_t e[6]; } a6_u32;

typedef vec2_g_i32 *r_vec2_g_i32 GS_ALIGN1;
typedef vec2_g_f32 *r_vec2_g_f32 GS_ALIGN1;
typedef struct gfx_Event_g3 gfx_Event_g3;
struct gfx_Event_g3 {
    int32_t kind_g;
    int32_t scancode_g;
    int32_t keycode_g;
    int32_t mods_g;
    uint8_t down_g;
    uint8_t repeat_g;
    int32_t button_g;
    int32_t clicks_g;
    uint32_t codepoint_g;
    float x_g;
    float y_g;
};

typedef struct { gfx_Event_g3 *data; int64_t len; } sl_gfx_Event_g3;

typedef struct Scene_g Scene_g;
struct Scene_g {
    gfx_mat4_g3 view_proj_g;
    vec4_g_f32 eye_g;
    vec4_g_f32 target_g;
    a16_vec4_g_f32 lights_g;
    vec4_g_f32 haze_g;
    vec4_g_f32 sun_g;
};

typedef struct Sky_g Sky_g;
struct Sky_g {
    vec4_g_f32 ahead_g;
    vec4_g_f32 right_g;
    vec4_g_f32 up_g;
    vec4_g_f32 info_g;
    vec4_g_f32 sun_g;
    vec4_g_f32 haze_g;
};

typedef struct gfx_PassDesc_g3 gfx_PassDesc_g3;
typedef struct { gfx_Texture_g3 e[4]; } a4_gfx_Texture_g3;

struct gfx_PassDesc_g3 {
    a4_gfx_Texture_g3 color_g;
    a4_gfx_Texture_g3 resolve_g;
    gfx_Texture_g3 depth_g;
    int32_t layer_g;
    int32_t mip_g;
    uint8_t clear_color_g;
    uint8_t clear_depth_g;
    vec4_g_f32 color_value_g;
    float depth_value_g;
};

typedef gfx_PassDesc_g3 *r_gfx_PassDesc_g3 GS_ALIGN1;
typedef struct { Sky_g e[1]; } a1_Sky_g;

typedef struct { gfx_mat4_g3 e[1]; } a1_gfx_mat4_g3;

typedef struct { Scene_g e[1]; } a1_Scene_g;

typedef struct { vec4_g_f32 e[1]; } a1_vec4_g_f32;

typedef struct { sl_u8 e[9]; } a9_sl_u8;

typedef struct HudVertex_g HudVertex_g;
struct HudVertex_g {
    vec2_g_f32 pos_g;
    vec2_g_f32 uv_g;
    a4_u8 color_g;
};

typedef struct { HudVertex_g e[6]; } a6_HudVertex_g;

typedef struct { sl_u8 e[4]; } a4_sl_u8;

typedef struct { Session_g e[1]; } a1_Session_g;

typedef struct gfx_Readback_g3 gfx_Readback_g3;
struct gfx_Readback_g3 {
    uint32_t id_g;
};

typedef struct gfx_ComputePipeline_g3 gfx_ComputePipeline_g3;
struct gfx_ComputePipeline_g3 {
    uint32_t id_g;
};

typedef struct { gfx_Buffer_g3 *data; int64_t len; } sl_gfx_Buffer_g3;

typedef struct { gfx_Texture_g3 *data; int64_t len; } sl_gfx_Texture_g3;

typedef struct gfx_TextureView_g3 gfx_TextureView_g3;
typedef struct { gfx_TextureView_g3 *data; int64_t len; } sl_gfx_TextureView_g3;

struct gfx_TextureView_g3 {
    gfx_Texture_g3 texture_g;
    int32_t mip_g;
    int32_t layer_g;
};

typedef gs_u64 *r_u64 GS_ALIGN1;
typedef struct ByteSet_g ByteSet_g;
typedef ByteSet_g *r_ByteSet_g GS_ALIGN1;
typedef struct { uint8_t e[256]; } a256_b;

typedef struct { uint8_t e[3]; } a3_u8;

struct ByteSet_g {
    a256_b members_g;
    uint8_t kind_g;
    uint8_t invert_g;
    a3_u8 bytes_g;
    a16_u8 lo_g;
    a16_u8 hi_g;
};

typedef gs_i32 *r_i32 GS_ALIGN1;
#pragma pack(pop)

#ifdef __cplusplus
extern "C" {
#endif
void goose_init(int argc, char **argv);
void goose_exit(void);
gs_i64 mc_world_volume(void);
gs_i64 mc_session_bytes(void);
uint8_t mc_open(r_Session_g gs_export_arg0, gs_u32 gs_export_arg1, gs_i64 gs_export_arg2, uint8_t gs_export_arg3);
FrameState_g mc_step(r_Session_g gs_export_arg0_2, Controls_g gs_export_arg1_2);
FrameState_g mc_inspect(r_Session_g gs_export_arg0_3);
void mc_step_ptr(r_Session_g gs_export_arg0_4, r_Controls_g gs_export_arg1_3, r_FrameState_g gs_export_arg2_2);
void mc_inspect_ptr(r_Session_g gs_export_arg0_5, r_FrameState_g gs_export_arg1_4);
gs_i64 mc_world_snapshot(r_Session_g gs_export_arg0_6, sl_u8 gs_export_arg1_5, r_i64 gs_export_arg2_3);
gs_i64 mc_world_apply(r_Session_g gs_export_arg0_7, gs_i64 gs_export_arg1_6, sl_i32 gs_export_arg2_4, sl_u8 gs_export_arg3_2);
gs_i64 mc_player_fly(r_Session_g gs_export_arg0_8, gs_f32 gs_export_arg1_7, gs_f32 gs_export_arg2_5, gs_f32 gs_export_arg3_3, gs_f32 gs_export_arg4, gs_f32 gs_export_arg5);
gs_i64 mc_player_land(r_Session_g gs_export_arg0_9);
void mc_close(r_Session_g gs_export_arg0_10);
#ifdef __cplusplus
}
#endif
